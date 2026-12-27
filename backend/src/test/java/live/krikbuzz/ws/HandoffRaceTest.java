package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * Replay/live handoff. Each test fixes WHEN a ball commits relative to subscriber registration, the replay read and the
 * switch to LIVE, using hooks on the fake database, so the interleaving is deterministic.
 * Setup: balls 1..100 exist, the client has processed up to 95, balls 101 (and 102) are the contested ones.
 */
class HandoffRaceTest {

    private Rig rig() {
        Rig r = new Rig(100, 500);        // the dispatcher was created when the last committed seq was 100
        r.feed.commitRange(1, 100);
        return r;
    }

    private static void assertExactlyOnce(FakeSink sink, long from, long to) {
        assertEquals(Rig.range(from, to), sink.seqs());
        assertEquals(1, sink.types().stream().filter("live"::equals).count(), "exactly one live marker");
    }

    @Test void commitImmediatelyBeforeRegistration() throws Exception {
        Rig r = rig();
        r.feed.commit(101);
        r.channel.drainOnce();                                        // dispatched to nobody: cursor 101
        FakeSink sink = new FakeSink();
        Subscriber s = r.start(95, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(7, 5000));                         // 96..101 + live
        assertExactlyOnce(sink, 96, 101);
        assertEquals(0, s.duplicatesDropped());
    }

    @Test void commitBetweenRegistrationAndTheFirstReplayQuery() throws Exception {
        Rig r = rig();
        FakeSink sink = new FakeSink();
        Subscriber s = r.register(95, sink, Rig.DEFAULT);             // registered, replay not yet started
        r.feed.beforeRead = FakeFeed.once(() -> { r.feed.commit(101, 102); r.channel.drainOnce(); });
        s.start();
        assertTrue(sink.awaitCount(8, 5000));                         // 96..102 + live
        assertExactlyOnce(sink, 96, 102);
        assertEquals(2, s.duplicatesDropped(), "found by the replay read AND offered live: second copy dropped");
    }

    @Test void commitAfterTheFinalReplayQueryButBeforeTheSwitchToLive() throws Exception {
        Rig r = rig();
        FakeSink sink = new FakeSink();
        Subscriber s = r.register(95, sink, Rig.DEFAULT);
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(101, 102); r.channel.drainOnce(); });
        s.start();
        assertTrue(sink.awaitCount(8, 5000));
        assertExactlyOnce(sink, 96, 102);
        assertEquals(0, s.duplicatesDropped(), "the replay page predates them: they come from the handoff buffer");
        assertEquals(Subscriber.State.LIVE, s.state());
    }

    @Test void commitJustAfterTheSwitchToLive() throws Exception {
        Rig r = rig();
        FakeSink sink = new FakeSink();
        r.start(95, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(6, 5000));                         // 96..100 + live
        r.feed.commit(101);
        r.channel.drainOnce();
        assertTrue(sink.awaitCount(7, 5000));
        assertEquals(Rig.range(96, 101), sink.seqs());
        assertEquals("live", sink.types().get(5), "live marker sits between replay and the first live ball");
    }

    @Test void oneBallBeforeTheReadAndOneAfterTheLastRead() throws Exception {
        Rig r = rig();
        FakeSink sink = new FakeSink();
        Subscriber s = r.register(95, sink, Rig.DEFAULT);
        r.feed.beforeRead = FakeFeed.once(() -> { r.feed.commit(101); r.channel.drainOnce(); });
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(102); r.channel.drainOnce(); });
        s.start();
        assertTrue(sink.awaitCount(8, 5000));
        assertExactlyOnce(sink, 96, 102);
        assertEquals(1, s.duplicatesDropped());
    }

    @Test void handoffBufferOverflowFailsOnlyThatSubscriber() throws Exception {
        Rig r = rig();
        FakeSink healthy = new FakeSink();
        Subscriber ok = r.start(100, healthy, Rig.DEFAULT);          // already caught up: goes live at once
        assertTrue(healthy.awaitCount(1, 5000));
        FakeSink sink = new FakeSink();
        Subscriber s = r.register(95, sink, new Subscriber.Limits(1000, 2, 500, 5000));
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(101, 102, 103); r.channel.drainOnce(); });
        s.start();
        assertEquals(FailureReason.BUFFER_OVERFLOW, r.awaitFailure(5000));
        assertEquals(1013, FailureReason.BUFFER_OVERFLOW.closeCode);
        assertEquals(Subscriber.State.FAILED, s.state());
        assertTrue(healthy.awaitCount(4, 5000));
        assertEquals(Rig.range(101, 103), healthy.seqs(), "the healthy subscriber is unaffected");
        assertEquals(Subscriber.State.LIVE, ok.state());
        assertTrue(r.failures.isEmpty(), "only one subscriber failed");
    }

    @Test void afterAnOverflowAReconnectFromTheLastProcessedSeqYieldsACompleteStream() throws Exception {
        Rig r = rig();
        FakeSink first = new FakeSink();
        Subscriber s = r.register(95, first, new Subscriber.Limits(1000, 2, 500, 5000));
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(101, 102, 103); r.channel.drainOnce(); });
        s.start();
        assertEquals(FailureReason.BUFFER_OVERFLOW, r.awaitFailure(5000));
        assertEquals(Subscriber.State.FAILED, s.state());
        // The failure hit before the replay page reached the queue, and nothing is sent after a failure.
        // Whatever the client did receive is a contiguous prefix; it resumes from the last one it processed.
        List<Long> got = first.seqs();
        assertEquals(Rig.range(96, 95 + got.size()), got, "what was delivered is a gapless prefix");
        long lastProcessed = got.isEmpty() ? 95 : got.get(got.size() - 1);
        FakeSink second = new FakeSink();
        r.start(lastProcessed, second, Rig.DEFAULT);
        assertTrue(second.awaitCount(103 - (int) lastProcessed + 1, 5000));   // remaining balls + live
        List<Long> all = new java.util.ArrayList<>(got);
        all.addAll(second.seqs());
        assertEquals(Rig.range(96, 103), all, "first connection + reconnect = every ball exactly once");
    }

    @Test void randomisedConcurrentSubscribersNeverLoseOrDuplicateABall() throws Exception {
        Rig r = new Rig(0, 25);
        r.channel.start();
        int total = 300, subscribers = 14;
        Random seed = new Random(42);
        Thread writer = new Thread(() -> {
            for (long seq = 1; seq <= total; seq++) {
                r.feed.commit(seq);
                LockSupport.parkNanos(150_000 + ThreadLocalRandom.current().nextInt(300_000));
            }
        });
        writer.start();
        FakeSink[] sinks = new FakeSink[subscribers];
        long[] sinces = new long[subscribers];
        for (int i = 0; i < subscribers; i++) {
            LockSupport.parkNanos(seed.nextInt(4_000_000));
            sinces[i] = r.feed.lastSeq("m") == 0 ? 0 : (long) seed.nextInt((int) r.feed.lastSeq("m") + 1);
            sinks[i] = new FakeSink();
            r.start(sinces[i], sinks[i], new Subscriber.Limits(1000, 1000, 25, 5000));
        }
        writer.join();
        try {
            for (int i = 0; i < subscribers; i++) {
                int expected = (int) (total - sinces[i]);
                long deadline = System.nanoTime() + 20_000_000_000L;
                while (sinks[i].seqs().size() < expected && System.nanoTime() < deadline) {
                    assertTrue(sinks[i].awaitCount(sinks[i].messages().size() + 1, 1000) || sinks[i].seqs().size() >= expected);
                }
                assertEquals(Rig.range(sinces[i] + 1, total), sinks[i].seqs(), "subscriber " + i + " since=" + sinces[i]);
            }
        } finally {
            r.channel.stop();
        }
    }
}
