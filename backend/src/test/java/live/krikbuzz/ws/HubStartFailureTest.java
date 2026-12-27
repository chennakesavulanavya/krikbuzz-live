package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** START_FAILED through the real MatchHub subscribe/start path, with controlled thread-creation failures. */
class HubStartFailureTest {
    static final int GRACE = 1000;
    final HubFeeds db = new HubFeeds();
    final HubThreadLog log = new HubThreadLog();
    final AtomicInteger created = new AtomicInteger();
    volatile IntPredicate failWriterStart = n -> false;      // n = how many subscriber threads were requested so far (1-based)
    volatile IntPredicate failNewThread = n -> false;

    /** Writer whose start() throws: it exists (state NEW) but never runs. */
    static final class Boom extends Thread {
        Boom(Runnable r) { super(r); }
        @Override public synchronized void start() { throw new IllegalStateException("cannot start thread"); }
    }

    final MatchHub hub = new MatchHub(db, new WsMessages(new ObjectMapper()),
            new WsProperties(null, null, 5, 100, null, null, 5000, GRACE), r -> {
                int n = created.incrementAndGet();
                if (failNewThread.test(n)) throw new IllegalStateException("cannot create thread");
                if (failWriterStart.test(n)) { Thread t = new Boom(r); log.subscriberThreads.add(t); return t; }
                return log.subscribers.newThread(r);
            }, log.closers);

    @AfterEach
    void cleanup() {
        hub.shutdown();
        log.assertNoLeaks(5000);
    }

    private static boolean dispatcherGone(String id) { return Await.until(() -> Await.threads("ws-dispatch-" + id).isEmpty(), 5000); }

    @Test
    void aWriterThatCannotStartIsNeverJoinedAndTheSessionIsClosedAtOnce() {
        failWriterStart = n -> n == 1;
        RecSink sink = new RecSink();
        long t0 = System.nanoTime();
        assertThrows(IllegalStateException.class, () -> hub.subscribe("sf1", 0, sink));
        assertTrue(Await.until(() -> sink.closes() == 1, 5000), "session closed: a join of the NEW writer would have thrown and skipped the close");
        long ms = (sink.closeNanos.get() - t0) / 1_000_000L;
        assertTrue(ms < GRACE / 2, "closed immediately, not after the grace: " + ms);
        assertEquals(List.of("c:1011:internal"), sink.snap(), "no frames: there is no writer to send one");
        assertEquals(0, hub.channelCount());
        assertEquals(0, hub.subscriberCount("sf1"));
        assertTrue(dispatcherGone("sf1"));
    }

    @Test
    void whenTheReplayThreadCannotBeCreatedTheLiveWriterSendsInternalErrorAndEverythingIsCleanedUp() {
        failNewThread = n -> n == 2;                          // writer (1) starts, replay (2) fails
        RecSink sink = new RecSink();
        assertThrows(IllegalStateException.class, () -> hub.subscribe("sf2", 0, sink));
        assertTrue(Await.until(() -> sink.closes() == 1, 5000));
        List<String> ev = sink.snap();
        assertEquals(List.of("w:error", "c:1011:internal"), ev);
        assertEquals("internal_error", sink.lastFrameCode(), "START_FAILED is reported as internal_error, not feed_error");
        assertEquals(0, hub.channelCount());
        assertEquals(0, hub.subscriberCount("sf2"));
        assertTrue(dispatcherGone("sf2"));
        assertEquals(1, sink.closes());
    }

    @Test
    void aFailedStartNeverLeavesAnOrphanAndNeverDisturbsAHealthySubscriberOfTheSameMatch() throws Exception {
        db.feed("sf3").commit(1);
        RecSink healthy = new RecSink();
        Subscriber h = hub.subscribe("sf3", 0, healthy);
        healthy.subscriber = h;
        assertTrue(Await.until(() -> healthy.ballSeqs().equals(List.of(1L)), 5000));
        int before = created.get();
        failWriterStart = n -> n == before + 1;               // the next subscriber's writer cannot start
        RecSink bad = new RecSink();
        assertThrows(IllegalStateException.class, () -> hub.subscribe("sf3", 0, bad));
        assertTrue(Await.until(() -> bad.closes() == 1, 5000));
        assertEquals(List.of("c:1011:internal"), bad.snap());
        assertEquals(1, hub.subscriberCount("sf3"), "only the healthy subscriber is registered");
        assertTrue(hub.hasChannel("sf3"), "the shared channel and its dispatcher stay");
        db.feed("sf3").commit(2);
        assertTrue(Await.until(() -> healthy.ballSeqs().equals(List.of(1L, 2L)), 5000), "healthy subscriber unaffected");
        assertEquals(0, healthy.closes());
        h.close();
        assertFalse(hub.hasChannel("sf3"), "last subscriber gone: channel removed");
        assertTrue(dispatcherGone("sf3"));
    }
}
