package live.krikbuzz.match.simulator;

/**
 * Pure timing rules of the simulator (all values in nanoseconds of one monotonic clock).
 *
 * <p>The next tick starts at {@code max(lastStart + interval, completion + minGap)}. A quick tick therefore stays on the
 * {@code interval} grid (no drift); a tick that overran does <em>not</em> leave overdue slots behind: those are skipped
 * and the next tick starts at least {@code minGap} after the previous one ended, never back-to-back and never overlapping.
 * After failures the start is additionally pushed out by an exponential backoff.
 */
record TickPolicy(long intervalNanos, long minGapNanos, long backoffCapNanos) {
    static final int MAX_BACKOFF_DOUBLINGS = 4;

    static TickPolicy of(SimulatorProperties p) {
        return new TickPolicy(p.intervalMs() * 1_000_000L, p.minGapMs() * 1_000_000L, p.backoffCapMs() * 1_000_000L);
    }

    long nextStart(long lastStart, long completion, int consecutiveFailures) {
        long next = Math.max(lastStart + intervalNanos, completion + minGapNanos);
        if (consecutiveFailures > 0) next = Math.max(next, completion + backoff(consecutiveFailures));
        return next;
    }

    /** interval * 2^min(k, 4), capped: with a 2 s interval 4 s, 8 s, 16 s, then 30 s. */
    long backoff(int consecutiveFailures) {
        long d = intervalNanos << Math.min(Math.max(consecutiveFailures, 0), MAX_BACKOFF_DOUBLINGS);
        return Math.min(backoffCapNanos, d);
    }
}
