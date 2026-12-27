package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Hub/channel lifecycle: removal, recreation, dispatcher death, failed start, shutdown races. Unique match ids per test. */
class ChannelLifecycleTest {
    private final MatchHubTest.MultiFeed db = new MatchHubTest.MultiFeed();
    private final WsMessages codec = new WsMessages(new ObjectMapper());
    private final WsProperties props = new WsProperties(null, null, 5, 100, null, null, 5000);
    private final MatchHub hub = new MatchHub(db, codec, props);

    @AfterEach void tearDown() { hub.shutdown(); }

    private static boolean dispatcherGone(String id) { return Await.until(() -> Await.threads("ws-dispatch-" + id).isEmpty(), 5000); }

    @Test void theOldDispatcherThreadTerminatesAfterImmediateRemoval() throws Exception {
        FakeSink sink = new FakeSink();
        Subscriber s = hub.subscribe("rm", 0, sink);
        assertTrue(sink.awaitCount(1, 5000));
        assertEquals(1, Await.threads("ws-dispatch-rm").size());
        s.close();
        assertFalse(hub.hasChannel("rm"));
        assertTrue(dispatcherGone("rm"), "removed channel's dispatcher thread is still alive");
    }

    @Test void aBallCommittedAtTheRemovalRecreationBoundaryIsDeliveredExactlyOnce() throws Exception {
        db.feed("bd").commitRange(1, 5);
        FakeSink first = new FakeSink();
        Subscriber s1 = hub.subscribe("bd", 5, first);
        assertTrue(first.awaitCount(1, 5000));
        s1.close();                                             // channel removed here
        db.feed("bd").commit(6);                                // committed in the gap, nobody listening
        FakeSink second = new FakeSink();
        hub.subscribe("bd", 5, second);                         // client's cursor is still 5
        assertTrue(second.awaitCount(2, 5000));                 // ball 6 + live
        db.feed("bd").commit(7);
        assertTrue(second.awaitCount(3, 5000));
        assertEquals(List.of(6L, 7L), second.seqs());
        assertTrue(dispatcherGone("bd") || hub.hasChannel("bd"));
    }

    @Test void aStaleLastSeqReadFollowedByRegistrationStillRecoversEveryBallExactlyOnce() throws Exception {
        db.feed("st").commitRange(1, 5);
        // The new channel's cursor is read as 5; ball 6 commits right after that read, before registration completes.
        db.feed("st").afterLastSeq = FakeFeed.once(() -> db.feed("st").commit(6));
        FakeSink sink = new FakeSink();
        hub.subscribe("st", 5, sink);
        assertTrue(sink.awaitCount(2, 5000));
        db.feed("st").commit(7);
        assertTrue(sink.awaitCount(3, 5000));
        assertEquals(List.of(6L, 7L), sink.seqs());
        assertEquals(1, sink.types().stream().filter("live"::equals).count());
    }

    @Test void oldAndNewDispatcherOverlapNeitherDuplicatesNorReorders() throws Exception {
        db.feed("ov").commitRange(1, 3);
        CountDownLatch entered = new CountDownLatch(1), gate = new CountDownLatch(1);
        AtomicBoolean armed = new AtomicBoolean();
        db.feed("ov").beforeRead = () -> {
            if (Thread.currentThread().getName().startsWith("ws-dispatch-ov") && armed.compareAndSet(false, true)) {
                entered.countDown();
                try { gate.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        FakeSink a = new FakeSink();
        Subscriber s1 = hub.subscribe("ov", 3, a);
        assertTrue(entered.await(5, TimeUnit.SECONDS), "old dispatcher never reached its read");
        s1.close();                                             // old dispatcher is parked inside a read, channel gone
        assertFalse(hub.hasChannel("ov"));

        FakeSink b = new FakeSink();
        hub.subscribe("ov", 3, b);                              // brand new channel and dispatcher
        db.feed("ov").commitRange(4, 8);
        assertTrue(b.awaitCount(6, 5000));                      // 4..8 + live
        gate.countDown();                                       // the old dispatcher resumes with a stale view
        db.feed("ov").commit(9);
        assertTrue(b.awaitCount(7, 5000));
        assertEquals(Rig.range(4, 9), b.seqs());
        assertEquals(1, Await.threads("ws-dispatch-ov").size(), "old dispatcher must have exited");
        assertTrue(a.seqs().isEmpty(), "the closed subscriber received nothing from the old dispatcher");
    }

    @Test void aFailedSubscriberStartLeavesNoRegistrationChannelOrDispatcher() {
        ThreadFactory failing = r -> { throw new IllegalStateException("cannot create thread"); };
        MatchHub h = new MatchHub(db, codec, props, failing);
        try {
            FakeSink sink = new FakeSink();
            assertThrows(IllegalStateException.class, () -> h.subscribe("fs", 0, sink));
            assertEquals(0, h.channelCount());
            assertEquals(0, h.subscriberCount("fs"));
            assertTrue(dispatcherGone("fs"));
            assertTrue(Await.until(() -> !sink.closes.isEmpty(), 5000));
            assertTrue(sink.closes.get(0).startsWith("1011"), sink.closes.toString());
        } finally { h.shutdown(); }
    }

    @Test void aDispatcherKilledByAnErrorFailsItsSubscribersRemovesTheChannelAndAllowsAFreshSubscribe() throws Exception {
        FakeSink sink = new FakeSink();
        hub.subscribe("dd", 0, sink);
        assertTrue(sink.awaitCount(1, 5000));
        AtomicBoolean armed = new AtomicBoolean(true);
        db.feed("dd").beforeRead = () -> {
            if (armed.get() && Thread.currentThread().getName().startsWith("ws-dispatch-dd")) throw new AssertionError("fatal in dispatcher");
        };
        assertTrue(Await.until(() -> !sink.closes.isEmpty(), 5000), "subscriber was not failed when its dispatcher died");
        assertTrue(sink.closes.get(0).startsWith("1011"), sink.closes.toString());
        assertTrue(Await.until(() -> !hub.hasChannel("dd"), 5000), "dead channel left registered");
        assertTrue(dispatcherGone("dd"));

        armed.set(false);
        FakeSink fresh = new FakeSink();
        hub.subscribe("dd", 0, fresh);
        db.feed("dd").commit(1);
        assertTrue(fresh.awaitCount(2, 5000));
        assertEquals(List.of(1L), fresh.seqs());
    }

    @Test void subscribeAfterShutdownIsRejectedAndLeavesNothing() {
        hub.shutdown();
        assertThrows(IllegalStateException.class, () -> hub.subscribe("sd", 0, new FakeSink()));
        assertEquals(0, hub.channelCount());
    }

    @Test void subscribeRacingWithShutdownNeverLeavesAnOrphan() throws Exception {
        for (int round = 0; round < 25; round++) {
            MatchHub h = new MatchHub(db, codec, props);
            int threads = 4;
            ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
            CountDownLatch go = new CountDownLatch(1);
            List<FakeSink> sinks = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                fs.add(pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < 20; i++) {
                        FakeSink sink = new FakeSink();
                        try { h.subscribe("race", 0, sink); sinks.add(sink); }
                        catch (IllegalStateException rejected) { /* shutting down: acceptable */ }
                    }
                    return null;
                }));
            }
            fs.add(pool.submit(() -> { go.await(); h.shutdown(); return null; }));
            go.countDown();
            for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
            pool.shutdown();
            h.shutdown();
            assertEquals(0, h.channelCount(), "round " + round + ": channel survived shutdown");
            for (FakeSink s : sinks) assertTrue(Await.until(() -> !s.closes.isEmpty(), 5000), "round " + round + ": subscriber never closed");
            assertTrue(dispatcherGone("race"), "round " + round + ": dispatcher thread leaked");
        }
    }
}
