package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import live.krikbuzz.match.BallView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MatchHubTest {
    /** Several independent in-memory databases behind one reader, recording every read's lower bound. */
    static final class MultiFeed implements BallFeedReader {
        final Map<String, FakeFeed> feeds = new ConcurrentHashMap<>();
        final CopyOnWriteArrayList<Long> sinces = new CopyOnWriteArrayList<>();
        FakeFeed feed(String id) { return feeds.computeIfAbsent(id, k -> new FakeFeed()); }
        @Override public List<BallView> since(String m, long since, int limit) { sinces.add(since); return feed(m).since(m, since, limit); }
        @Override public long lastSeq(String m) {
            if (m.equals("boom")) throw new IllegalStateException("db down");
            return feed(m).lastSeq(m);
        }
    }

    private final MultiFeed db = new MultiFeed();
    private final MatchHub hub = new MatchHub(db, new WsMessages(new ObjectMapper()), new WsProperties(null, null, 5, 100, null, null, 5000));

    @AfterEach void tearDown() { hub.shutdown(); }

    @Test void oneChannelPerMatch_removedWhenTheLastSubscriberLeaves() throws Exception {
        FakeSink a = new FakeSink(), b = new FakeSink(), c = new FakeSink();
        Subscriber sa = hub.subscribe("m1", 0, a), sb = hub.subscribe("m1", 0, b);
        Subscriber sc = hub.subscribe("m2", 0, c);
        assertEquals(2, hub.channelCount());
        assertEquals(2, hub.subscriberCount("m1"));
        db.feed("m1").commitRange(1, 3);
        db.feed("m2").commit(1);
        assertTrue(a.awaitCount(4, 5000) && b.awaitCount(4, 5000) && c.awaitCount(2, 5000));
        assertEquals(List.of(1L, 2L, 3L), a.seqs());
        assertEquals(List.of(1L, 2L, 3L), b.seqs());
        assertEquals(List.of(1L), c.seqs(), "m2 only sees its own balls");
        sa.close();
        assertEquals(1, hub.subscriberCount("m1"));
        sb.close();
        assertFalse(hub.hasChannel("m1"), "empty channel is removed and its dispatcher stopped");
        assertTrue(hub.hasChannel("m2"));
        sc.close();
        assertEquals(0, hub.channelCount());
    }

    @Test void aRecreatedChannelStartsAtTheCurrentLastSeqAndDoesNotReReadHistory() throws Exception {
        db.feed("m").commitRange(1, 50);
        FakeSink first = new FakeSink();
        Subscriber s1 = hub.subscribe("m", 50, first);
        assertTrue(first.awaitCount(1, 5000));
        s1.close();
        assertFalse(hub.hasChannel("m"));
        db.sinces.clear();
        db.feed("m").commit(51);
        FakeSink second = new FakeSink();
        hub.subscribe("m", 50, second);
        assertTrue(second.awaitCount(2, 5000));                        // ball 51 + live
        assertEquals(List.of(51L), second.seqs());
        assertTrue(db.sinces.stream().allMatch(s -> s >= 50), "no read below 50 after the channel was recreated: " + db.sinces);
    }

    @Test void registrationIsNeverLostToAConcurrentChannelRemoval() throws Exception {
        FakeFeed feed = db.feed("m");
        AtomicInteger next = new AtomicInteger();
        int threads = 6, iterations = 120;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < iterations; i++) {
                    FakeSink sink = new FakeSink();
                    Subscriber s = hub.subscribe("m", feed.lastSeq("m"), sink);   // channel appears and disappears constantly
                    assertTrue(sink.awaitCount(1, 5000), "never went live");
                    synchronized (feed) { feed.commit(next.incrementAndGet()); }
                    assertTrue(sink.awaitCount(2, 5000), "a ball committed after registration was lost (iteration " + i + ")");
                    s.close();
                }
                return null;
            }));
        }
        go.countDown();
        for (var f : fs) f.get(120, TimeUnit.SECONDS);
        pool.shutdown();
        assertEquals(0, hub.channelCount(), "everything cleaned up");
    }

    @Test void failureToStartAChannelPropagatesAndLeavesNothingBehind() {
        assertThrows(IllegalStateException.class, () -> hub.subscribe("boom", 0, new FakeSink()));
        assertEquals(0, hub.channelCount());
    }

    @Test void shutdownClosesEverySubscriberWith1001() throws Exception {
        FakeSink a = new FakeSink(), b = new FakeSink();
        hub.subscribe("m1", 0, a);
        hub.subscribe("m2", 0, b);
        assertTrue(a.awaitCount(1, 5000) && b.awaitCount(1, 5000));
        hub.shutdown();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while ((a.closes.isEmpty() || b.closes.isEmpty()) && System.nanoTime() < deadline) Thread.onSpinWait();
        assertEquals(List.of("1001:server_shutdown"), a.closes);
        assertEquals(List.of("1001:server_shutdown"), b.closes);
        assertEquals(0, hub.channelCount());
    }
}
