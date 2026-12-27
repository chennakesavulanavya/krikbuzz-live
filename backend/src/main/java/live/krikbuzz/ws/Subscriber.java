package live.krikbuzz.ws;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.concurrent.locks.LockSupport;
import live.krikbuzz.match.BallView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One connected client. Receives balls from two sources that must never be confused:
 * the match dispatcher (offer) and its own database replay.
 *
 * <p>Invariants:
 * <ul>
 *   <li>{@code sentSeq} advances only after a message was accepted by the bounded outbound queue, inside {@link #lock}.
 *       "Queued" is not "received": the client's own last processed seq stays the reconnect cursor.</li>
 *   <li>Only {@code seq == sentSeq + 1} is ever queued; older seq are dropped as duplicates, newer seq mean a gap,
 *       which is closed by reading the database, never by skipping.</li>
 *   <li>{@link #lock} guards only in-memory state. No database call, socket write, blocking queue operation or wait
 *       happens while it is held, and no second lock is ever taken inside it, so deadlock is impossible by construction.</li>
 *   <li>Socket writes happen only on this subscriber's own writer thread; a stalled peer blocks nobody else.</li>
 * </ul>
 */
final class Subscriber {
    enum State { REPLAYING, LIVE, FAILED }

    /**
     * @param terminalGraceMs how long the closer waits for the writer; 0 = legacy behaviour exactly (unconditional writer
     *                        interrupt on failure, no terminal frame, no wait, immediate close)
     */
    record Limits(int outboundCapacity, int bufferCapacity, int pageSize, long stallTimeoutMs, long terminalGraceMs) {
        /** Compatibility: the pre-C2 four-setting form means legacy behaviour (grace 0). */
        Limits(int outboundCapacity, int bufferCapacity, int pageSize, long stallTimeoutMs) {
            this(outboundCapacity, bufferCapacity, pageSize, stallTimeoutMs, 0L);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Subscriber.class);
    private static final int REPLAY_OK = 0, REPLAY_GAP = 1, REPLAY_FAILED = 2;
    private static final int HANDOFF_DONE = 0, HANDOFF_MORE_DATA = 1, HANDOFF_QUEUE_FULL = 2;

    private final String matchId;
    private final BallFeedReader reader;
    private final WsMessages codec;
    private final OutboundSink sink;
    private final Limits limits;
    private final ThreadFactory threads;
    private final BiConsumer<Subscriber, FailureReason> onFailure;

    private final Object lock = new Object();
    private final ArrayBlockingQueue<String> outbound;          // bounded
    private final ArrayDeque<Frame> buffer = new ArrayDeque<>(); // bounded by limits.bufferCapacity, guarded by lock
    private long sentSeq;                                        // guarded by lock
    private volatile State state = State.REPLAYING;              // written only under lock
    private volatile FailureReason failure;
    private volatile Thread writer;
    private final boolean terminalMode;                          // limits.terminalGraceMs > 0; false = legacy behaviour exactly
    private boolean idle;                                        // writer is parked in take(); guarded by lock (terminal mode)
    private volatile String terminal;                            // the single terminal error frame, written by the writer only
    private volatile Thread replayWaiter;                        // replay thread while parked waiting for queue space
    private final AtomicBoolean replayActive = new AtomicBoolean();
    private final AtomicLong duplicatesDropped = new AtomicLong();
    private final AtomicLong gapRecoveries = new AtomicLong();
    private final AtomicLong handoffWaits = new AtomicLong();

    Subscriber(String matchId, long since, BallFeedReader reader, WsMessages codec, OutboundSink sink, Limits limits,
            ThreadFactory threads, BiConsumer<Subscriber, FailureReason> onFailure) {
        this.matchId = matchId;
        this.sentSeq = since;
        this.reader = reader;
        this.codec = codec;
        this.sink = sink;
        this.limits = limits;
        this.terminalMode = limits.terminalGraceMs() > 0;
        this.threads = threads;
        this.onFailure = onFailure;
        this.outbound = new ArrayBlockingQueue<>(limits.outboundCapacity());
    }

    String matchId() { return matchId; }
    State state() { return state; }
    FailureReason failure() { return failure; }
    long duplicatesDropped() { return duplicatesDropped.get(); }
    long gapRecoveries() { return gapRecoveries.get(); }
    long handoffWaits() { return handoffWaits.get(); }
    long sentSeq() { synchronized (lock) { return sentSeq; } }
    Object lockForTest() { return lock; }
    /** Test seam (package-private): the writer thread, or null before start(). */
    Thread writerThread() { return writer; }

    /** Starts the writer and the replay. The subscriber must already be registered with its channel. */
    void start() {
        Thread w = threads.newThread(this::writeLoop);
        writer = w;
        w.start();
        ensureReplay();
    }

    /** Client left. */
    void close() {
        fail(FailureReason.CLIENT_CLOSED);
    }

    /**
     * Called off every lock on the closer thread. In terminal mode it first gives the writer up to terminalGraceMs to
     * finish its in-flight send and write the terminal frame, so the close frame follows it; then it closes the session.
     * The close is the only escalation and the writer is never interrupted here. Closing the session does NOT by itself
     * free a writer parked inside a blocking send (Tomcat 10.1.50, StalledPeerGraceIntegrationTest): such a writer ends when
     * Tomcat's send timeout (send-stall-timeout-ms) fires, so its lifetime is bounded by that setting, not by the grace.
     * A writer that has not been started (NEW) is never joined.
     */
    void closeSink(FailureReason reason) {
        if (terminalMode) {
            Thread w = writer;
            if (w != null && w.isAlive()) {
                try {
                    w.join(Duration.ofMillis(limits.terminalGraceMs()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();              // still close below
                }
            }
        }
        sink.close(reason.closeCode, reason.closeText);
    }

    // ---------------------------------------------------------------- dispatcher side

    /** Called by the match dispatcher, in strictly ascending seq. Never blocks and never touches I/O. */
    void offer(Frame f) {
        FailureReason failed = null;
        boolean needReplay = false;
        synchronized (lock) {
            switch (state) {
                case FAILED -> { return; }
                case REPLAYING -> {
                    if (f.seq() <= sentSeq) duplicatesDropped.incrementAndGet();
                    else if (buffer.size() >= limits.bufferCapacity()) failed = FailureReason.BUFFER_OVERFLOW;
                    else buffer.addLast(f);
                }
                case LIVE -> {
                    if (f.seq() <= sentSeq) duplicatesDropped.incrementAndGet();
                    else if (f.seq() == sentSeq + 1) {
                        if (!enqueueLocked(f)) failed = FailureReason.SLOW_CONSUMER;
                    } else {                                   // gap: never skip, go and read the missing range
                        state = State.REPLAYING;
                        buffer.addLast(f);
                        gapRecoveries.incrementAndGet();
                        needReplay = true;
                    }
                }
            }
        }
        if (failed != null) fail(failed);
        else if (needReplay) ensureReplay();
    }

    /** Non-blocking. The only place (besides handoff/replay variants) where sentSeq advances: after a successful offer. */
    private boolean enqueueLocked(Frame f) {
        if (!outbound.offer(f.json())) return false;
        sentSeq = f.seq();
        return true;
    }

    // ---------------------------------------------------------------- replay side

    private void ensureReplay() {
        if (replayActive.compareAndSet(false, true)) {
            threads.newThread(this::replayLoop).start();
        }
    }

    private void replayLoop() {
        try {
            do {
                replayUntilLiveOrFailed();
                replayActive.set(false);
                // a gap may have switched us back to REPLAYING after the last check: re-arm instead of stranding
            } while (state == State.REPLAYING && replayActive.compareAndSet(false, true));
        } catch (RuntimeException e) {
            log.warn("Replay failed for match {}: {}", matchId, e.toString());
            replayActive.set(false);
            fail(FailureReason.FEED_ERROR);
        }
    }

    private void replayUntilLiveOrFailed() {
        while (state == State.REPLAYING) {
            long from;
            synchronized (lock) { from = sentSeq; }
            List<BallView> page = reader.since(matchId, from, limits.pageSize());   // database read: no lock held
            for (BallView v : page) {
                int r = deliverReplayed(v);
                if (r == REPLAY_FAILED) return;
                if (r == REPLAY_GAP) break;                                          // re-read from sentSeq
            }
            if (state == State.FAILED) return;
            if (page.size() >= limits.pageSize()) continue;                          // maybe more behind this page
            // A full outbound queue is handled INSIDE handoffWhenRoom: it retries the handoff on the data already
            // buffered. The database is read again only when the handoff reports a genuine gap.
            if (handoffWhenRoom() == HANDOFF_DONE) return;
        }
    }

    /**
     * Runs the handoff, and while the outbound queue has no room, waits for the writer outside every lock and retries
     * on the buffered data. No database access happens here. The wait is event-driven (the writer unparks this thread
     * each time it frees a slot, fail() unparks it too) and bounded: it gives up with SLOW_CONSUMER when the queue makes
     * no progress for the stall timeout. Still REPLAYING while we wait, so nothing is lost; the dispatcher meanwhile only
     * appends to the bounded buffer (overflow there fails this subscriber, see offer()).
     *
     * @return HANDOFF_DONE (live, or failed) or HANDOFF_MORE_DATA (a gap: the caller must read the database)
     */
    private int handoffWhenRoom() {
        long deadline = 0;
        long lastSent = -1;
        while (true) {
            int h = tryHandoff();
            if (h != HANDOFF_QUEUE_FULL) return h;
            long sent = sentSeq();
            long now = System.nanoTime();
            if (deadline == 0 || sent != lastSent) {                                 // first block, or progress was made
                deadline = now + limits.stallTimeoutMs() * 1_000_000L;
                lastSent = sent;
            } else if (now - deadline >= 0) {
                fail(FailureReason.SLOW_CONSUMER);
                return HANDOFF_DONE;
            }
            handoffWaits.incrementAndGet();
            if (!awaitWriterProgress(deadline)) {                                    // interrupted: stop cleanly, never spin
                fail(FailureReason.SHUTDOWN);
                return HANDOFF_DONE;
            }
            if (state == State.FAILED) return HANDOFF_DONE;
        }
    }

    private int deliverReplayed(BallView v) {
        String json = codec.ball(v);
        long deadline = System.nanoTime() + limits.stallTimeoutMs() * 1_000_000L;
        while (true) {
            synchronized (lock) {
                if (state == State.FAILED) return REPLAY_FAILED;
                if (v.seq() <= sentSeq) return REPLAY_OK;                            // already delivered
                if (v.seq() != sentSeq + 1) return REPLAY_GAP;                       // never skip
                if (outbound.offer(json)) { sentSeq = v.seq(); return REPLAY_OK; }
            }
            if (System.nanoTime() - deadline >= 0) { fail(FailureReason.SLOW_CONSUMER); return REPLAY_FAILED; }
            if (!awaitWriterProgress(deadline)) {                                    // wait for the writer, outside the lock
                fail(FailureReason.SHUTDOWN);
                return REPLAY_FAILED;
            }
        }
    }

    /**
     * Parks the replay thread (never under a lock) until the writer frees queue space, the subscriber fails, or the
     * deadline passes. The waiter is published BEFORE the final capacity check, so a slot freed in between cannot be
     * missed (the writer either sees the waiter and unparks it, or we see the capacity).
     *
     * @return false if the thread was interrupted. The interrupt flag is consumed, so the caller exits instead of
     *         spinning on a park that returns immediately.
     */
    private boolean awaitWriterProgress(long deadlineNanos) {
        if (Thread.interrupted()) return false;
        replayWaiter = Thread.currentThread();
        try {
            if (outbound.remainingCapacity() > 0 || state == State.FAILED) return true;
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining > 0) LockSupport.parkNanos(this, remaining);
            return !Thread.interrupted();
        } finally {
            replayWaiter = null;
        }
    }

    private void wakeReplay() {
        Thread t = replayWaiter;
        if (t != null) LockSupport.unpark(t);
    }

    /**
     * Replay/live barrier. Under the lock (so no offer() can interleave) drain the buffer through the sequence gate and,
     * only if nothing is missing, announce "live" and flip state.
     *
     * @return HANDOFF_DONE (now LIVE, or already FAILED), HANDOFF_MORE_DATA (a gap: read the database again) or
     *         HANDOFF_QUEUE_FULL (the outbound queue has no room yet: wait for the writer, then retry)
     */
    private int tryHandoff() {
        synchronized (lock) {
            if (state == State.FAILED) return HANDOFF_DONE;
            while (!buffer.isEmpty()) {
                Frame f = buffer.peekFirst();
                if (f.seq() <= sentSeq) { buffer.pollFirst(); duplicatesDropped.incrementAndGet(); continue; }
                if (f.seq() == sentSeq + 1) {
                    if (!enqueueLocked(f)) return HANDOFF_QUEUE_FULL;                // not consumed: stays in the buffer
                    buffer.pollFirst();
                    continue;
                }
                return HANDOFF_MORE_DATA;                                            // missing range is in the database
            }
            if (!outbound.offer(codec.live(sentSeq))) return HANDOFF_QUEUE_FULL;
            state = State.LIVE;
            return HANDOFF_DONE;
        }
    }
    // ---------------------------------------------------------------- writer and failure

    private void writeLoop() {
        if (terminalMode) writeLoopWithTerminal();
        else writeLoopLegacy();
    }

    /** Pre-C2 writer, kept verbatim for terminal-grace-ms = 0. */
    private void writeLoopLegacy() {
        try {
            while (state != State.FAILED) {
                String m = outbound.take();
                wakeReplay();                                        // a slot was freed: a waiting replay may retry
                if (state == State.FAILED) return;
                sink.write(m);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (state != State.FAILED) {
                log.debug("Send failed on match {}: {}", matchId, e.toString());
                fail(FailureReason.SEND_ERROR);
            }
        }
    }

    /**
     * Writer with the C2 terminal frame. Invariant: fail() interrupts this thread only while it is idle, i.e. parked in
     * take(); both the idle flag and fail()'s decision are made under the lock, and the writer clears a pending
     * interrupt right after leaving the idle section, so an interrupt can never be delivered during sink.write.
     * The writer is the only thread that sends after start-up, including the single terminal frame.
     */
    private void writeLoopWithTerminal() {
        boolean sendFailed = false;
        while (true) {
            synchronized (lock) {
                if (state == State.FAILED) break;
                idle = true;
            }
            String m = null;
            try {
                m = outbound.take();
            } catch (InterruptedException e) {
                // woken by fail() (state FAILED) or by a stray interrupt (state not FAILED): decided below
            } finally {
                synchronized (lock) { idle = false; }
                Thread.interrupted();                                // an interrupt that raced past take(): never carry it into a write
            }
            if (m == null) {
                if (state != State.FAILED) {                         // nobody failed us, yet we were interrupted: do not strand the subscriber
                    log.warn("Writer for match {} was interrupted unexpectedly", matchId);
                    fail(FailureReason.INTERNAL);
                }
                break;
            }
            if (state == State.FAILED) break;                        // queued balls after a failure are dropped; the client's own cursor recovers them
            wakeReplay();                                            // a slot was freed: a waiting replay may retry
            try {
                sink.write(m);
            } catch (Exception e) {
                sendFailed = true;
                if (state != State.FAILED) {
                    log.debug("Send failed on match {}: {}", matchId, e.toString());
                    fail(FailureReason.SEND_ERROR);
                }
                break;
            }
        }
        String t = terminal;                                         // published by fail() before it set FAILED
        if (t != null && !sendFailed) {
            try {
                sink.write(t);                                       // best effort, at most once, last frame of this connection
            } catch (Exception e) {
                log.debug("Terminal frame not delivered on match {}: {}", matchId, e.toString());   // no second failure, closing proceeds
            }
        }
    }

    /** Idempotent: the first failure wins. The callback (unregister + asynchronous close) runs outside the lock. */
    void fail(FailureReason reason) {
        String frame = terminalMode && reason.errorCode != null ? codec.error(reason.errorCode) : null;   // pure encoding, before the lock
        synchronized (lock) {
            if (state == State.FAILED) return;
            terminal = frame;                                        // before FAILED becomes visible
            failure = reason;
            state = State.FAILED;
            buffer.clear();
            if (terminalMode) {
                Thread w = writer;
                if (idle && w != null) w.interrupt();                // idle writer only: never during sink.write
            }
        }
        if (!terminalMode) {
            Thread w = writer;
            if (w != null) w.interrupt();                            // legacy: unconditional, exactly as before
        }
        wakeReplay();                                                // a replay parked for queue space leaves at once
        onFailure.accept(this, reason);
    }
}
