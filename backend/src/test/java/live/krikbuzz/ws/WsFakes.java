package live.krikbuzz.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import live.krikbuzz.match.BallView;

/** In-memory "database": committed balls, with hooks to commit at exact moments of a read. */
final class FakeFeed implements BallFeedReader {
    private final TreeMap<Long, BallView> committed = new TreeMap<>();
    volatile Runnable beforeRead = () -> {};
    volatile Runnable afterRead = () -> {};
    volatile Supplier<Object> lockProbe;                         // a subscriber lock that must NOT be held during a read
    final AtomicInteger lockViolations = new AtomicInteger();
    final AtomicInteger reads = new AtomicInteger();
    /** Hooks model "something commits during THIS read". A hook that itself reads (via drainOnce) must not trigger hooks. */
    private final ThreadLocal<Boolean> inHook = ThreadLocal.withInitial(() -> false);

    private void runHook(Runnable hook) {
        if (inHook.get()) return;
        inHook.set(true);
        try { hook.run(); } finally { inHook.set(false); }
    }

    static BallView view(long seq) {
        return new BallView(seq, 1, (int) ((seq - 1) / 6), (int) ((seq - 1) % 6) + 1, true, "Bat", "Bowl", 1, null, 0, 1, false, null, null);
    }

    /** Wraps a hook so it fires on its first invocation only (hooks re-enter via drainOnce -> since). */
    static Runnable once(Runnable r) {
        AtomicBoolean done = new AtomicBoolean();
        return () -> { if (done.compareAndSet(false, true)) r.run(); };
    }

    synchronized void commit(long... seqs) { for (long s : seqs) committed.put(s, view(s)); }
    synchronized void commitRange(long from, long to) { for (long s = from; s <= to; s++) committed.put(s, view(s)); }

    @Override
    public List<BallView> since(String matchId, long since, int limit) {
        Supplier<Object> p = lockProbe;
        if (p != null && Thread.holdsLock(p.get())) lockViolations.incrementAndGet();
        runHook(beforeRead);
        List<BallView> page;
        synchronized (this) { page = committed.tailMap(since, false).values().stream().limit(limit).toList(); }
        runHook(afterRead);
        reads.incrementAndGet();
        return page;
    }

    /** Runs right AFTER lastSeq computed its answer and BEFORE the caller sees it: models a stale cursor read. */
    volatile Runnable afterLastSeq = () -> {};

    @Override
    public long lastSeq(String matchId) {
        long v;
        synchronized (this) { v = committed.isEmpty() ? 0 : committed.lastKey(); }
        runHook(afterLastSeq);
        return v;
    }
}

/** Waits for an asynchronous condition without fixed sleeps: returns as soon as it holds, fails at the timeout. */
final class Await {
    static boolean until(java.util.function.BooleanSupplier cond, long ms) {
        long deadline = System.nanoTime() + ms * 1_000_000L;
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() - deadline >= 0) return false;
            java.util.concurrent.locks.LockSupport.parkNanos(500_000L);
        }
        return true;
    }

    /** Live threads whose name starts with the prefix. */
    static List<Thread> threads(String prefix) {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith(prefix) && t.isAlive()).toList();
    }
}

/** Records what a client socket would receive; can be made to block like a stalled peer. */
final class FakeSink implements OutboundSink {
    static final ObjectMapper JSON = new ObjectMapper();
    private final ReentrantLock l = new ReentrantLock();
    private final Condition changed = l.newCondition();
    private final List<String> written = new ArrayList<>();
    private int entries;
    volatile CountDownLatch block;
    volatile Supplier<Object> lockProbe;
    final AtomicInteger lockViolations = new AtomicInteger();
    final CopyOnWriteArrayList<String> closes = new CopyOnWriteArrayList<>();

    @Override
    public void write(String json) throws Exception {
        Supplier<Object> p = lockProbe;
        if (p != null && Thread.holdsLock(p.get())) lockViolations.incrementAndGet();
        l.lock();
        try { entries++; changed.signalAll(); } finally { l.unlock(); }
        CountDownLatch b = block;
        if (b != null) b.await();                                // a stalled TCP peer
        l.lock();
        try { written.add(json); changed.signalAll(); } finally { l.unlock(); }
    }

    @Override
    public void close(int code, String reason) {
        Supplier<Object> p = lockProbe;
        if (p != null && Thread.holdsLock(p.get())) lockViolations.incrementAndGet();
        closes.add(code + ":" + reason);
    }

    boolean awaitCount(int n, long ms) throws InterruptedException {
        long nanos = TimeUnit.MILLISECONDS.toNanos(ms);
        l.lock();
        try {
            while (written.size() < n) { if (nanos <= 0) return false; nanos = changed.awaitNanos(nanos); }
            return true;
        } finally { l.unlock(); }
    }

    boolean awaitEntries(int n, long ms) throws InterruptedException {
        long nanos = TimeUnit.MILLISECONDS.toNanos(ms);
        l.lock();
        try {
            while (entries < n) { if (nanos <= 0) return false; nanos = changed.awaitNanos(nanos); }
            return true;
        } finally { l.unlock(); }
    }

    List<String> messages() { l.lock(); try { return List.copyOf(written); } finally { l.unlock(); } }

    List<String> types() { return messages().stream().map(m -> parse(m).get("type").asText()).toList(); }

    /** seq of every "ball" message, in arrival order. */
    List<Long> seqs() {
        return messages().stream().map(FakeSink::parse).filter(n -> n.get("type").asText().equals("ball"))
                .map(n -> n.get("ball").get("seq").asLong()).toList();
    }

    static JsonNode parse(String s) {
        try { return JSON.readTree(s); } catch (Exception e) { throw new IllegalStateException(e); }
    }
}

/** One match worth of dispatcher + subscribers wired like MatchHub does, minus threads and Spring. */
final class Rig {
    static final Subscriber.Limits DEFAULT = new Subscriber.Limits(1000, 1000, 500, 5000);
    final FakeFeed feed = new FakeFeed();
    final WsMessages codec = new WsMessages(new ObjectMapper());
    final MatchChannel channel;
    /** Every thread a subscriber creates, in creation order: writer first, then replay. */
    final List<Thread> created = new CopyOnWriteArrayList<>();
    final ThreadFactory threads = r -> { Thread t = Thread.ofVirtual().unstarted(r); created.add(t); return t; };
    final LinkedBlockingQueue<FailureReason> failures = new LinkedBlockingQueue<>();
    final AtomicInteger callbackLockViolations = new AtomicInteger();

    Rig(long initialCursor, int pageSize) {
        channel = new MatchChannel("m", feed, codec, pageSize, 5, initialCursor);
    }

    /** Registered with the dispatcher but not started: lets a test arrange hooks between registration and replay. */
    Subscriber register(long since, FakeSink sink, Subscriber.Limits limits) {
        Subscriber[] holder = new Subscriber[1];
        holder[0] = new Subscriber("m", since, feed, codec, sink, limits, threads, (s, r) -> {
            if (Thread.holdsLock(s.lockForTest())) callbackLockViolations.incrementAndGet();
            failures.add(r);
            channel.unregister(s);
        });
        channel.register(holder[0]);
        return holder[0];
    }

    Subscriber start(long since, FakeSink sink, Subscriber.Limits limits) {
        Subscriber s = register(since, sink, limits);
        s.start();
        return s;
    }

    Frame frame(long seq) { return new Frame(seq, codec.ball(FakeFeed.view(seq))); }

    FailureReason awaitFailure(long ms) throws InterruptedException { return failures.poll(ms, TimeUnit.MILLISECONDS); }

    static List<Long> range(long from, long to) {
        List<Long> r = new ArrayList<>();
        for (long s = from; s <= to; s++) r.add(s);
        return r;
    }
}
