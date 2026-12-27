package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The real MatchHub with a subscriber whose writer is stuck for good (its sink ignores close(), like a socket that never
 * frees the send). Termination must stay bounded by the grace, must never interrupt the writer, must clean up at once
 * and must not touch other subscribers or matches.
 */
class HubShutdownStuckWriterTest {
    static final long GRACE = 300;
    final HubFeeds db = new HubFeeds();
    final HubThreadLog threads = new HubThreadLog();
    final CountDownLatch release = new CountDownLatch(1);
    final MatchHub hub = new MatchHub(db, new WsMessages(new ObjectMapper()),
            new WsProperties(null, null, 5, 100, null, null, 5000, (int) GRACE), threads.subscribers, threads.closers);

    @AfterEach
    void releaseAndCheckLeaks() {
        release.countDown();
        hub.shutdown();
        threads.assertNoLeaks(8000);
        assertTrue(Await.until(() -> Await.threads("ws-dispatch-hs").isEmpty(), 5000), "dispatcher leaked");
    }

    private RecSink stuckSink() { RecSink s = new RecSink(); s.stuck = release; return s; }

    private Subscriber join(String match, long since, RecSink sink) {
        Subscriber s = hub.subscribe(match, since, sink);
        sink.subscriber = s;
        return s;
    }

    private static void waitStuck(RecSink s) { assertTrue(Await.until(() -> s.ballWritesEntered.get() >= 1, 5000), "writer reached the stuck write"); }

    private static long msSince(long nanos) { return (System.nanoTime() - nanos) / 1_000_000L; }

    @Test
    void aStuckSubscriberIsClosedAfterTheGraceWithoutInterruptAndNobodyElseIsAffected_thenHubShutdownIsBoundedToo() throws Exception {
        db.feed("hs1").commit(1);
        db.feed("hs2").commit(1);
        RecSink stuck1 = stuckSink(), healthy1 = new RecSink(), healthy2 = new RecSink();
        Subscriber s1 = join("hs1", 0, stuck1);
        waitStuck(stuck1);
        join("hs1", 0, healthy1);
        join("hs2", 0, healthy2);
        assertTrue(Await.until(() -> healthy1.ballSeqs().size() == 1 && healthy2.ballSeqs().size() == 1, 5000));

        // --- phase 1: only the stuck subscriber fails
        long t0 = System.nanoTime();
        s1.fail(FailureReason.SLOW_CONSUMER);
        assertEquals(1, hub.subscriberCount("hs1"), "stuck subscriber unregistered at once, healthy one kept");
        assertTrue(hub.hasChannel("hs1") && hub.hasChannel("hs2"));
        assertTrue(Await.until(() -> stuck1.closes() == 1, 5000), "session closed");
        long closedAfter = (stuck1.closeNanos.get() - t0) / 1_000_000L;
        assertTrue(closedAfter >= GRACE - 50, "closed before the grace: " + closedAfter);
        assertTrue(closedAfter < GRACE + 3000, "close not bounded: " + closedAfter);
        assertTrue(stuck1.writerAliveAtClose, "writer is still stuck when the session is closed");
        Thread.sleep(150);
        assertTrue(s1.writerThread().isAlive(), "no interrupt after the grace expired: the stuck writer is still there");
        assertEquals(0, stuck1.interrupts.get());
        assertEquals(List.of("c:1013:slow_consumer"), stuck1.snap().stream().filter(e -> e.startsWith("c:")).toList());

        db.feed("hs1").commit(2);
        db.feed("hs2").commit(2);
        assertTrue(Await.until(() -> healthy1.ballSeqs().equals(List.of(1L, 2L)) && healthy2.ballSeqs().equals(List.of(1L, 2L)), 5000),
                "unrelated subscribers and matches keep receiving");
        assertEquals(0, healthy1.closes() + healthy2.closes());
        assertEquals(0, healthy1.count("w:error") + healthy2.count("w:error"));

        // --- phase 2: a second stuck subscriber, then the hub shuts down
        RecSink stuck2 = stuckSink();
        Subscriber s2 = join("hs1", 1, stuck2);
        waitStuck(stuck2);
        long t1 = System.nanoTime();
        hub.shutdown();
        assertTrue(msSince(t1) < 1000, "shutdown must not wait for a stuck writer: " + msSince(t1) + " ms");
        assertEquals(0, hub.channelCount());
        assertEquals(0, hub.subscriberCount("hs1") + hub.subscriberCount("hs2"));
        for (RecSink h : List.of(healthy1, healthy2)) {
            assertTrue(Await.until(() -> h.closes() == 1, 5000));
            List<String> ev = h.snap();
            assertEquals(List.of("w:error", "c:1001:server_shutdown"), ev.subList(ev.size() - 2, ev.size()));
            assertEquals("server_shutdown", h.lastFrameCode());
        }
        assertTrue(Await.until(() -> stuck2.closes() == 1, 5000));
        long closed2 = (stuck2.closeNanos.get() - t1) / 1_000_000L;
        assertTrue(closed2 >= GRACE - 50 && closed2 < GRACE + 3000, "stuck close after the grace: " + closed2);
        assertTrue(stuck2.writerAliveAtClose);
        assertEquals(0, stuck2.interrupts.get());
        assertTrue(s2.writerThread().isAlive());

        // the peers finally free the writers: everything ends, nothing left behind
        release.countDown();
        threads.assertNoLeaks(8000);
        assertEquals(0, stuck1.interrupts.get() + stuck2.interrupts.get());
        assertEquals(1, stuck2.closes());
    }
}
