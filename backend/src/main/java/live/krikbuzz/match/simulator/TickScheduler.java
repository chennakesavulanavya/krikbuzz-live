package live.krikbuzz.match.simulator;

/** One-shot timer abstraction so the simulator's timing can be tested with a manual clock (no real sleeps). */
public interface TickScheduler {
    /** Runs {@code task} once after {@code delayNanos}. Never throws after the scheduler is closed (returns an inert handle). */
    Handle schedule(Runnable task, long delayNanos);

    interface Handle {
        void cancel();
    }
}
