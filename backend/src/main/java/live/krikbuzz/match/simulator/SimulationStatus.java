package live.krikbuzz.match.simulator;

import java.time.Instant;

/** Wire format of the simulator status. {@code lastErrorCategory} is a fixed vocabulary, never an exception message. */
public record SimulationStatus(String matchId, boolean running, int intervalMs, long ballsGenerated, int currentInnings,
        long lastSeq, Instant startedAt, int consecutiveFailures, long raceSkips, long lateTicks, String lastErrorCategory,
        String stoppedReason) {}
