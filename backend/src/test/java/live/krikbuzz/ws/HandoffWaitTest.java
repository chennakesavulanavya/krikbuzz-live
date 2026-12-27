package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * The replay/live handoff when the outbound queue is momentarily full. Scenario used throughout: the client's socket is
 * stalled, the replay delivered balls 1..2, and live balls sit in the handoff buffer. The handoff cannot enqueue them
 * (queue capacity 3), so the replay thread must wait for the writer, outside every lock, WITHOUT re-reading the database.
 */
class HandoffWaitTest {
    private static final Subscriber.Limits STALLABLE = new Subscriber.Limits(3, 1000, 100, 10_000);

    /** Starts a stalled subscriber and returns once its replay thread is waiting inside the handoff. */
    private Subscriber blockedAtHandoff(Rig r, FakeSink sink, Subscriber.Limits limits, long... buffered) {
        r.feed.commitRange(1, 2);
        sink.block = new CountDownLatch(1);
        Subscriber s = r.register(0, sink, limits);
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(buffered); r.channel.drainOnce(); });
        s.start();
        assertTrue(Await.until(() -> s.handoffWaits() >= 1, 5000), "the handoff never reached the full-queue wait");
        return s;
    }

    private static Thread replayThread(Rig r, int createdBefore) { return r.created.get(createdBefore + 1); }

    @Test void whileTheHandoffWaitsForQueueSpaceTheDatabaseIsNotReadAgain() throws Exception {
        Rig r = new Rig(2, 100);
        FakeSink sink = new FakeSink();
        Subscriber s = blockedAtHandoff(r, sink, STALLABLE, 3, 4, 5);
        int readsWhenBlocked = r.feed.reads.get();
        long waitsWhenBlocked = s.handoffWaits();

        // A polling implementation would issue ~1 read per millisecond here (the defect this test pins down).
        // There is no event to wait for -- nothing may happen while the peer is stalled -- so this is a real interval.
        LockSupport.parkNanos(300_000_000L);
        assertEquals(readsWhenBlocked, r.feed.reads.get(), "reader.since() was called again while only the queue was full");
        assertTrue(s.handoffWaits() <= waitsWhenBlocked + 2, "handoff retried without any queue progress: " + s.handoffWaits());
        assertEquals(Subscriber.State.REPLAYING, s.state());

        sink.block.countDown();                                       // the writer frees capacity: handoff completes
        assertTrue(sink.awaitCount(6, 5000));                         // balls 1..5 + live
        assertEquals(Rig.range(1, 5), sink.seqs());
        assertEquals("live", sink.types().get(5));
        assertEquals(Subscriber.State.LIVE, s.state());
        assertEquals(readsWhenBlocked, r.feed.reads.get(), "completing the handoff needed no further database read");
        assertTrue(r.failures.isEmpty());
    }

    @Test void handoffSucceedsOnceTheWriterFreesCapacity_inOrder_withoutLoss() throws Exception {
        Rig r = new Rig(2, 100);
        FakeSink sink = new FakeSink();
        Subscriber s = blockedAtHandoff(r, sink, STALLABLE, 3, 4, 5);
        sink.block.countDown();
        assertTrue(sink.awaitCount(6, 5000));
        assertEquals(Rig.range(1, 5), sink.seqs());
        assertEquals(1, sink.types().stream().filter("live"::equals).count());
        assertEquals(5, s.sentSeq());
        assertEquals(0, s.duplicatesDropped());
    }

    @Test void handoffTimeoutFailsOnlyTheAffectedSubscriber() throws Exception {
        Rig r = new Rig(2, 100);
        r.feed.commitRange(1, 2);
        FakeSink healthy = new FakeSink();
        Subscriber ok = r.start(2, healthy, Rig.DEFAULT);
        assertTrue(healthy.awaitCount(1, 5000));
        Subscriber stalled = blockedAtHandoff(r, new FakeSink(), new Subscriber.Limits(3, 1000, 100, 300), 3, 4, 5);

        assertEquals(FailureReason.SLOW_CONSUMER, r.awaitFailure(5000));
        assertEquals(Subscriber.State.FAILED, stalled.state());
        r.feed.commit(6);
        r.channel.drainOnce();
        assertTrue(healthy.awaitCount(1 + 4, 5000));                  // live + 3,4,5,6
        assertEquals(List.of(3L, 4L, 5L, 6L), healthy.seqs());
        assertEquals(Subscriber.State.LIVE, ok.state());
        assertTrue(r.failures.isEmpty(), "exactly one failure in total");
        assertEquals(1, r.channel.subscribers().size());
    }

    @Test void bufferOverflowDuringTheWaitFailsOnlyThatSubscriberAndEndsItsReplayThreadAtOnce() throws Exception {
        Rig r = new Rig(2, 100);
        FakeSink healthy = new FakeSink();
        r.start(2, healthy, Rig.DEFAULT);
        assertTrue(healthy.awaitCount(1, 5000));
        int before = r.created.size();
        Subscriber s = blockedAtHandoff(r, new FakeSink(), new Subscriber.Limits(3, 2, 100, 10_000), 3, 4);
        Thread replay = replayThread(r, before);

        r.feed.commit(5, 6, 7);                                       // arrives WHILE the replay waits: buffer (cap 2) overflows
        r.channel.drainOnce();

        assertEquals(FailureReason.BUFFER_OVERFLOW, r.awaitFailure(5000));
        assertEquals(1013, FailureReason.BUFFER_OVERFLOW.closeCode);
        assertEquals(Subscriber.State.FAILED, s.state());
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> replay.join());      // not after the 10 s stall timeout
        assertTrue(healthy.awaitCount(1 + 5, 5000));
        assertEquals(Rig.range(3, 7), healthy.seqs());
        assertTrue(r.failures.isEmpty());
    }

    @Test void theDispatcherKeepsServingOtherSubscribersAndMatchesWhileOneSubscriberWaits() throws Exception {
        Rig a = new Rig(2, 100), b = new Rig(0, 100);
        a.feed.commitRange(1, 2);
        FakeSink healthyA = new FakeSink(), healthyB = new FakeSink();
        a.start(2, healthyA, Rig.DEFAULT);
        b.start(0, healthyB, Rig.DEFAULT);
        assertTrue(healthyA.awaitCount(1, 5000) && healthyB.awaitCount(1, 5000));
        Subscriber waiting = blockedAtHandoff(a, new FakeSink(), STALLABLE, 3, 4, 5);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (long seq = 6; seq <= 25; seq++) { a.feed.commit(seq); a.channel.drainOnce(); }
            b.feed.commitRange(1, 20);
            b.channel.drainOnce();
        });
        assertTrue(healthyA.awaitCount(1 + 23, 5000));                // live + 3..25
        assertEquals(Rig.range(3, 25), healthyA.seqs());
        assertTrue(healthyB.awaitCount(1 + 20, 5000));
        assertEquals(Rig.range(1, 20), healthyB.seqs());
        assertEquals(Subscriber.State.REPLAYING, waiting.state(), "the waiting subscriber is still waiting, not failed");
        assertTrue(a.failures.isEmpty() && b.failures.isEmpty());
    }

    @Test void disconnectDuringTheWaitEndsTheReplayThreadPromptly() throws Exception {
        Rig r = new Rig(2, 100);
        int before = r.created.size();
        Subscriber s = blockedAtHandoff(r, new FakeSink(), STALLABLE, 3, 4, 5);
        Thread replay = replayThread(r, before);
        assertTrue(replay.isAlive());

        s.close();                                                    // the client went away
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> replay.join());      // stall timeout is 10 s: this proves the wake-up
        assertEquals(FailureReason.CLIENT_CLOSED, r.awaitFailure(1000));
        assertTrue(r.channel.subscribers().isEmpty());
    }

    @Test void anInterruptedReplayThreadInTheHandoffWaitExitsCleanlyInsteadOfSpinning() throws Exception {
        Rig r = new Rig(2, 100);
        int before = r.created.size();
        Subscriber s = blockedAtHandoff(r, new FakeSink(), STALLABLE, 3, 4, 5);
        Thread replay = replayThread(r, before);

        replay.interrupt();
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> replay.join());
        assertEquals(FailureReason.SHUTDOWN, r.awaitFailure(1000));
        assertEquals(Subscriber.State.FAILED, s.state());
        assertTrue(s.handoffWaits() <= 3, "must not loop on an interrupted park: " + s.handoffWaits());
    }

    @Test void anInterruptedReplayThreadInThePerBallWaitExitsCleanlyToo() throws Exception {
        Rig r = new Rig(10, 100);
        r.feed.commitRange(1, 10);
        FakeSink sink = new FakeSink();
        sink.block = new CountDownLatch(1);
        int before = r.created.size();
        Subscriber s = r.register(0, sink, new Subscriber.Limits(2, 1000, 100, 10_000));
        s.start();
        Thread replay = replayThread(r, before);
        assertTrue(Await.until(() -> s.sentSeq() == 3 && replay.getState() == Thread.State.WAITING, 5000), "replay never parked on the full queue");

        replay.interrupt();
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> replay.join());
        assertEquals(FailureReason.SHUTDOWN, r.awaitFailure(1000));
        assertEquals(3, s.sentSeq(), "nothing beyond what the queue accepted was counted as sent");
    }
}
