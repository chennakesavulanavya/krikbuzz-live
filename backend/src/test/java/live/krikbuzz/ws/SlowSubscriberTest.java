package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** Isolation: a stalled client may fill and lose ITS queue; nobody else may notice. */
class SlowSubscriberTest {

    /** Starts a subscriber, waits for its live marker, then stalls its socket. */
    private Subscriber startStalled(Rig r, FakeSink sink, Subscriber.Limits limits, CountDownLatch gate) throws Exception {
        Subscriber s = r.start(0, sink, limits);
        assertTrue(sink.awaitCount(1, 5000));
        sink.block = gate;
        return s;
    }

    @Test void aStalledSubscriberDoesNotDelayAHealthySubscriber() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink healthy = new FakeSink(), slow = new FakeSink();
        r.start(0, healthy, Rig.DEFAULT);
        CountDownLatch gate = new CountDownLatch(1);
        startStalled(r, slow, Rig.DEFAULT, gate);
        assertTrue(healthy.awaitCount(1, 5000));

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (long seq = 1; seq <= 30; seq++) {
                r.feed.commit(seq);
                r.channel.drainOnce();                                // dispatcher never waits on the stalled socket
            }
        });
        assertTrue(healthy.awaitCount(31, 5000));
        assertEquals(Rig.range(1, 30), healthy.seqs());
        assertTrue(slow.seqs().isEmpty(), "the stalled peer has received nothing yet");

        gate.countDown();                                             // peer wakes up: it gets everything, in order, nothing lost
        assertTrue(slow.awaitCount(31, 5000));
        assertEquals(Rig.range(1, 30), slow.seqs());
        assertTrue(r.failures.isEmpty());
    }

    @Test void outboundOverflowClosesOnlyTheOverflowingSubscriberWithoutAdvancingItsSentSeq() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink healthy = new FakeSink(), slow = new FakeSink();
        Subscriber healthySub = r.start(0, healthy, Rig.DEFAULT);
        CountDownLatch gate = new CountDownLatch(1);
        Subscriber slowSub = startStalled(r, slow, new Subscriber.Limits(4, 1000, 100, 5000), gate);
        assertTrue(healthy.awaitCount(1, 5000));

        r.feed.commit(1);
        r.channel.drainOnce();
        assertTrue(slow.awaitEntries(2, 5000), "writer is now stuck inside the send of ball 1");   // live + ball 1
        for (long seq = 2; seq <= 10; seq++) { r.feed.commit(seq); r.channel.drainOnce(); }       // 2..5 fill the queue, 6 overflows

        assertEquals(FailureReason.SLOW_CONSUMER, r.awaitFailure(5000));
        assertEquals(Subscriber.State.FAILED, slowSub.state());
        assertEquals(5, slowSub.sentSeq(), "sentSeq counts only balls the queue accepted: 1 in flight + 4 queued; ball 6 was refused");
        assertEquals(1013, FailureReason.SLOW_CONSUMER.closeCode);
        assertTrue(healthy.awaitCount(11, 5000));
        assertEquals(Rig.range(1, 10), healthy.seqs());
        assertEquals(Subscriber.State.LIVE, healthySub.state());
        assertTrue(r.failures.isEmpty(), "no second failure");
        assertEquals(1, r.channel.subscribers().size(), "only the healthy one remains registered");
    }

    @Test void aReplayThatCannotMakeProgressGivesUpAfterTheStallTimeout() throws Exception {
        Rig r = new Rig(10, 100);
        r.feed.commitRange(1, 10);
        FakeSink sink = new FakeSink();
        sink.block = new CountDownLatch(1);                           // stalled from the very first byte
        Subscriber s = r.start(0, sink, new Subscriber.Limits(2, 1000, 100, 150));
        assertEquals(FailureReason.SLOW_CONSUMER, r.awaitFailure(5000));
        assertEquals(3, s.sentSeq(), "1 in flight + 2 queued; the next ball was never counted as sent");
        assertEquals(Subscriber.State.FAILED, s.state());
    }

    @Test void aFailedSinkWriteFailsOnlyThatSubscriber() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink healthy = new FakeSink();
        r.start(0, healthy, Rig.DEFAULT);
        OutboundSink broken = new OutboundSink() {
            @Override public void write(String json) throws Exception { throw new java.io.IOException("peer reset"); }
            @Override public void close(int code, String reason) {}
        };
        Subscriber b = new Subscriber("m", 0, r.feed, r.codec, broken, Rig.DEFAULT, r.threads, (s, why) -> { r.failures.add(why); r.channel.unregister(s); });
        r.channel.register(b);
        b.start();
        assertEquals(FailureReason.SEND_ERROR, r.awaitFailure(5000));
        r.feed.commit(1);
        r.channel.drainOnce();
        assertTrue(healthy.awaitCount(2, 5000));
        assertEquals(java.util.List.of(1L), healthy.seqs());
    }

    @Test void aHandoffThatFindsTheQueueMomentarilyFullWaitsInsteadOfFailing() throws Exception {
        Rig r = new Rig(2, 100);
        r.feed.commitRange(1, 2);
        FakeSink sink = new FakeSink();
        CountDownLatch gate = new CountDownLatch(1);
        sink.block = gate;                                            // peer is slow but alive
        Subscriber s = r.register(0, sink, new Subscriber.Limits(3, 1000, 100, 10_000));
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(3, 4, 5); r.channel.drainOnce(); });   // 3 balls wait in the handoff buffer
        s.start();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (s.handoffWaits() == 0 && System.nanoTime() < deadline) Thread.onSpinWait();
        assertTrue(s.handoffWaits() > 0, "handoff must have found the queue full");
        assertEquals(Subscriber.State.REPLAYING, s.state(), "waiting, not failed");
        assertTrue(r.failures.isEmpty());
        gate.countDown();                                             // peer catches up
        assertTrue(sink.awaitCount(6, 5000));                         // balls 1..5 + live
        assertEquals(Rig.range(1, 5), sink.seqs());
        assertEquals(Subscriber.State.LIVE, s.state());
        assertTrue(r.failures.isEmpty());
        assertEquals("live", sink.types().get(5));
    }

    @Test void aHandoffThatNeverGetsRoomFailsAfterTheStallTimeout() throws Exception {
        Rig r = new Rig(2, 100);
        r.feed.commitRange(1, 2);
        FakeSink sink = new FakeSink();
        sink.block = new CountDownLatch(1);                           // never wakes
        Subscriber s = r.register(0, sink, new Subscriber.Limits(3, 1000, 100, 200));
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(3, 4, 5); r.channel.drainOnce(); });
        s.start();
        assertEquals(FailureReason.SLOW_CONSUMER, r.awaitFailure(5000));
        assertEquals(Subscriber.State.FAILED, s.state());
    }
}