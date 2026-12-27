package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import live.krikbuzz.match.BallView;

/** Real-hub test support: a multi-match fake database, a socket stand-in that can be stuck for good, and thread logs. */
final class HubFeeds implements BallFeedReader {
    private final Map<String, FakeFeed> feeds = new ConcurrentHashMap<>();
    FakeFeed feed(String id) { return feeds.computeIfAbsent(id, k -> new FakeFeed()); }
    @Override public List<BallView> since(String m, long since, int limit) { return feed(m).since(m, since, limit); }
    @Override public long lastSeq(String m) { return feed(m).lastSeq(m); }
}

/** Records writes and closes in one ordered log. With a latch set it blocks every "ball" write and ignores close(): a stuck peer. */
class RecSink implements OutboundSink {
    final List<String> events = Collections.synchronizedList(new ArrayList<>());     // "w:<type>" / "c:<code>:<text>"
    final List<String> frames = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger interrupts = new AtomicInteger(), ballWritesEntered = new AtomicInteger();
    final AtomicLong closeNanos = new AtomicLong(-1);
    volatile boolean writerAliveAtClose;
    volatile Subscriber subscriber;                          // lets close() look at the writer
    volatile CountDownLatch stuck;                           // non-null: ball writes block until released; close() does NOT release

    @Override
    public void write(String json) throws Exception {
        String type = FakeSink.parse(json).get("type").asText();
        if (type.equals("ball")) {
            ballWritesEntered.incrementAndGet();
            CountDownLatch l = stuck;
            if (l != null) {
                try { while (!l.await(10, TimeUnit.MILLISECONDS)) { /* stuck */ } }
                catch (InterruptedException e) { interrupts.incrementAndGet(); throw e; }
            }
        }
        frames.add(json);
        events.add("w:" + type);
    }

    @Override
    public void close(int code, String reason) {
        Subscriber s = subscriber;
        Thread w = s == null ? null : s.writerThread();
        writerAliveAtClose = w != null && w.isAlive();
        closeNanos.compareAndSet(-1, System.nanoTime());
        events.add("c:" + code + ":" + reason);
    }

    List<String> snap() { synchronized (events) { return new ArrayList<>(events); } }
    long count(String e) { return snap().stream().filter(e::equals).count(); }
    long closes() { return snap().stream().filter(x -> x.startsWith("c:")).count(); }
    List<Long> ballSeqs() {
        synchronized (frames) {
            return frames.stream().map(FakeSink::parse).filter(n -> n.get("type").asText().equals("ball"))
                    .map(n -> n.get("ball").get("seq").asLong()).toList();
        }
    }
    String lastFrameCode() {
        synchronized (frames) {
            for (int i = frames.size() - 1; i >= 0; i--) {
                var n = FakeSink.parse(frames.get(i));
                if (n.get("type").asText().equals("error")) return n.get("code").asText();
            }
        }
        return null;
    }
}

/** Every writer/replay thread and every closer thread a hub creates, so leaks are checked exactly, per hub. */
final class HubThreadLog {
    final List<Thread> subscriberThreads = new CopyOnWriteArrayList<>();
    final List<Thread> closerThreads = new CopyOnWriteArrayList<>();
    final ThreadFactory subscribers = r -> { Thread t = Thread.ofVirtual().name("ws-sub-", 0).unstarted(r); subscriberThreads.add(t); return t; };
    final ThreadFactory closers = r -> { Thread t = Thread.ofVirtual().name("ws-close-", 0).unstarted(r); closerThreads.add(t); return t; };

    static boolean allDead(List<Thread> ts, long ms) {
        return Await.until(() -> ts.stream().noneMatch(Thread::isAlive), ms);
    }

    String alive() {
        List<String> a = new ArrayList<>();
        for (Thread t : subscriberThreads) if (t.isAlive()) a.add("sub:" + t);
        for (Thread t : closerThreads) if (t.isAlive()) a.add("closer:" + t);
        return a.toString();
    }

    /** Writer, replay and closer threads of this hub are all gone. */
    void assertNoLeaks(long ms) {
        assertTrue(allDead(subscriberThreads, ms), "leaked writer/replay threads: " + alive());
        assertTrue(allDead(closerThreads, ms), "leaked closer threads: " + alive());
    }
}
