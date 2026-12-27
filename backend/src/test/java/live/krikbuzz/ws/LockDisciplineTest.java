package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

/** No database read, socket write, socket close or failure callback may run while a subscriber's lock is held. */
class LockDisciplineTest {

    private static void probe(Rig r, FakeSink sink, Subscriber s) {
        r.feed.lockProbe = s::lockForTest;
        sink.lockProbe = s::lockForTest;
    }

    @Test void probeDetectsAViolation_soAZeroResultMeansSomething() {
        Rig r = new Rig(0, 10);
        FakeSink sink = new FakeSink();
        Subscriber s = r.register(0, sink, Rig.DEFAULT);
        probe(r, sink, s);
        synchronized (s.lockForTest()) {
            r.feed.since("m", 0, 10);                                  // deliberate violation
        }
        assertEquals(1, r.feed.lockViolations.get());
    }

    @Test void replayHandoffLiveOverflowAndCloseNeverTouchIoUnderTheLock() throws Exception {
        Rig r = new Rig(100, 500);
        r.feed.commitRange(1, 100);
        FakeSink sink = new FakeSink();
        Subscriber s = r.register(95, sink, new Subscriber.Limits(6, 3, 500, 5000));
        probe(r, sink, s);
        r.feed.beforeRead = FakeFeed.once(() -> { r.feed.commit(101); r.channel.drainOnce(); });
        r.feed.afterRead = FakeFeed.once(() -> { r.feed.commit(102); r.channel.drainOnce(); });
        s.start();
        assertTrue(sink.awaitCount(8, 5000));                          // replay + handoff + live
        sink.block = new CountDownLatch(1);                            // now stall the peer and overflow it
        for (long seq = 103; seq <= 115; seq++) { r.feed.commit(seq); r.channel.drainOnce(); }
        assertEquals(FailureReason.SLOW_CONSUMER, r.awaitFailure(5000));
        s.closeSink(FailureReason.SLOW_CONSUMER);                      // what the hub does, off-lock, on its own thread

        assertEquals(0, r.feed.lockViolations.get(), "database read under subscriber lock");
        assertEquals(0, sink.lockViolations.get(), "socket write/close under subscriber lock");
        assertEquals(0, r.callbackLockViolations.get(), "failure callback under subscriber lock");
        assertEquals(List.of("1013:slow_consumer"), sink.closes);
    }

    @Test void concurrentOfferFailCloseAndReplayDoNotDeadlock() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            for (int round = 0; round < 40; round++) {
                Rig r = new Rig(0, 50);
                List<Subscriber> subs = new ArrayList<>();
                for (int i = 0; i < 6; i++) subs.add(r.start(0, new FakeSink(), new Subscriber.Limits(8, 4, 50, 200)));
                Thread dispatcher = new Thread(() -> {
                    for (long seq = 1; seq <= 120; seq++) { r.feed.commit(seq); r.channel.drainOnce(); }
                });
                Thread closer = new Thread(() -> {
                    for (Subscriber s : subs) { Thread.yield(); if (ThreadLocalRandom.current().nextBoolean()) s.close(); }
                });
                dispatcher.start();
                closer.start();
                dispatcher.join();
                closer.join();
                for (Subscriber s : subs) s.fail(FailureReason.SHUTDOWN);
            }
            assertNull(ManagementFactory.getThreadMXBean().findDeadlockedThreads(), "deadlocked threads detected");
        });
    }
}
