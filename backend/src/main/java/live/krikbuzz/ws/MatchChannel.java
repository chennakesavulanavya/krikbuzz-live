package live.krikbuzz.ws;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;
import live.krikbuzz.match.BallView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-match dispatcher. Its only source of truth is the database: every poll it reads committed balls with
 * {@code seq > cursor}, in order, and offers each exactly once to the subscribers. It does not depend on the order in
 * which transaction callbacks fire (those can overtake each other); M2's row lock guarantees that commits happen in seq
 * order, so what a read can see is always a gapless prefix. Should it ever not be, the cursor is held, never advanced.
 *
 * <p>The cursor is independent of subscribers: a failed or slow subscriber never delays it.
 */
final class MatchChannel {
    private static final Logger log = LoggerFactory.getLogger(MatchChannel.class);

    private final String matchId;
    private final BallFeedReader reader;
    private final WsMessages codec;
    private final int pageSize;
    private final long pollNanos;
    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final AtomicLong gapStalls = new AtomicLong();
    private volatile long cursor;
    private volatile boolean running;
    private volatile Thread thread;
    private long lastGapLoggedAt = -1;

    private final Consumer<MatchChannel> onDeath;

    MatchChannel(String matchId, BallFeedReader reader, WsMessages codec, int pageSize, long pollMillis, long initialCursor) {
        this(matchId, reader, codec, pageSize, pollMillis, initialCursor, ch -> { });
    }

    /** @param onDeath called (once, on the dispatcher thread) if the thread ends WITHOUT stop() having been requested */
    MatchChannel(String matchId, BallFeedReader reader, WsMessages codec, int pageSize, long pollMillis, long initialCursor,
            Consumer<MatchChannel> onDeath) {
        this.matchId = matchId;
        this.reader = reader;
        this.codec = codec;
        this.pageSize = pageSize;
        this.pollNanos = pollMillis * 1_000_000L;
        this.cursor = initialCursor;
        this.onDeath = onDeath;
    }

    String matchId() { return matchId; }
    long cursor() { return cursor; }
    long gapStalls() { return gapStalls.get(); }
    void register(Subscriber s) { subscribers.add(s); }
    /** @return true if the subscriber was registered here (false: it belonged to another, e.g. an older, channel) */
    boolean unregister(Subscriber s) { return subscribers.remove(s); }
    boolean isEmpty() { return subscribers.isEmpty(); }
    List<Subscriber> subscribers() { return List.copyOf(subscribers); }

    void start() {
        running = true;
        Thread t = new Thread(this::run, "ws-dispatch-" + matchId);
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    /** Non-blocking: safe to call while holding a map bin lock. */
    void stop() {
        running = false;
        Thread t = thread;
        if (t != null) LockSupport.unpark(t);
    }

    /**
     * One read-and-dispatch step; the loop below only calls this. Public to the package so tests can drive the
     * dispatcher deterministically without a thread.
     *
     * @return number of balls dispatched
     */
    int drainOnce() {
        List<BallView> page = reader.since(matchId, cursor, pageSize);
        int dispatched = 0;
        for (BallView v : page) {
            if (v.seq() != cursor + 1) {                       // never skip: hold the cursor and look again next poll
                gapStalls.incrementAndGet();
                if (lastGapLoggedAt != cursor) {
                    lastGapLoggedAt = cursor;
                    log.error("Match {}: expected seq {} but the database returned {}; holding cursor", matchId, cursor + 1, v.seq());
                }
                break;
            }
            Frame f = new Frame(v.seq(), codec.ball(v));       // encoded once, shared by all subscribers
            for (Subscriber s : subscribers) {
                try {
                    s.offer(f);
                } catch (RuntimeException e) {                 // one subscriber can never break the dispatch loop
                    log.warn("Match {}: offering seq {} failed for one subscriber: {}", matchId, v.seq(), e.toString());
                    s.fail(FailureReason.INTERNAL);                 // a healthy socket, an internal fault: not a send error
                }
            }
            cursor = v.seq();
            dispatched++;
        }
        return dispatched;
    }

    private void run() {
        try {
            loop();
        } finally {
            // Leaving while still "running" means we did NOT stop on request: an Error (not caught below, on purpose,
            // it is not swallowed) or an interrupt. The channel must not stay registered with nobody serving it.
            if (running) {
                running = false;
                log.error("Match {}: dispatcher thread ended unexpectedly; failing its subscribers", matchId);
                onDeath.accept(this);
            }
        }
    }

    private void loop() {
        int failures = 0;
        while (running) {
            try {
                int n = drainOnce();
                failures = 0;
                if (n >= pageSize) continue;                   // more is waiting
                LockSupport.parkNanos(pollNanos);
            } catch (RuntimeException e) {                     // e.g. database briefly unavailable: keep cursor, back off
                failures++;
                if (failures == 1 || failures % 10 == 0) {
                    log.warn("Match {}: dispatcher read failed ({} in a row): {}", matchId, failures, e.toString());
                }
                LockSupport.parkNanos(Math.min(2_000_000_000L, pollNanos << Math.min(failures, 4)));
            }
            if (Thread.interrupted()) {                        // park returns at once while interrupted: leave, don't spin
                log.warn("Match {}: dispatcher interrupted", matchId);
                return;                                        // running is still true => treated as unexpected death
            }
        }
    }
}
