package live.krikbuzz.match.simulator;

import java.util.List;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration of the demo match simulator ({@code krikbuzz.simulator.*}).
 *
 * @param intervalMs                  target time between deliveries; 500..3000 so that "a ball at least every 3 s" holds
 * @param allowedMatchIds             the only matches that may be simulated (default: {@code demo})
 * @param minGapMs                    minimum time between the end of one tick and the start of the next (no back-to-back ticks)
 * @param backoffCapMs                upper bound of the failure backoff
 * @param invalidBallStopThreshold    consecutive {@code InvalidBallException}s that stop a job
 * @param unexpectedErrorStopThreshold consecutive unexpected (non-database) failures that stop a job
 * @param raceWarnThreshold           consecutive benign races after which they are treated as failures
 * @param seed                        optional generator seed (reproducible runs); null = random
 */
@ConfigurationProperties(prefix = "krikbuzz.simulator")
public record SimulatorProperties(Integer intervalMs, List<String> allowedMatchIds, Integer minGapMs, Integer backoffCapMs,
        Integer invalidBallStopThreshold, Integer unexpectedErrorStopThreshold, Integer raceWarnThreshold, Long seed) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");

    public SimulatorProperties {
        if (intervalMs == null) intervalMs = 2000;
        if (allowedMatchIds == null || allowedMatchIds.isEmpty()) allowedMatchIds = List.of("demo");
        if (minGapMs == null) minGapMs = 250;
        if (backoffCapMs == null) backoffCapMs = 30_000;
        if (invalidBallStopThreshold == null) invalidBallStopThreshold = 5;
        if (unexpectedErrorStopThreshold == null) unexpectedErrorStopThreshold = 20;
        if (raceWarnThreshold == null) raceWarnThreshold = 5;
        if (intervalMs < 500 || intervalMs > 3000) {
            throw new IllegalStateException("krikbuzz.simulator.interval-ms must be between 500 and 3000, was " + intervalMs);
        }
        if (minGapMs < 0 || minGapMs >= intervalMs) {
            throw new IllegalStateException("krikbuzz.simulator.min-gap-ms must be >= 0 and smaller than interval-ms, was " + minGapMs);
        }
        if (backoffCapMs < intervalMs) {
            throw new IllegalStateException("krikbuzz.simulator.backoff-cap-ms must be >= interval-ms, was " + backoffCapMs);
        }
        for (int v : new int[] {invalidBallStopThreshold, unexpectedErrorStopThreshold, raceWarnThreshold}) {
            if (v < 1) throw new IllegalStateException("krikbuzz.simulator thresholds must be >= 1");
        }
        for (String id : allowedMatchIds) {
            if (id == null || !ID.matcher(id).matches()) {
                throw new IllegalStateException("krikbuzz.simulator.allowed-match-ids contains an invalid match id");
            }
        }
        allowedMatchIds = List.copyOf(allowedMatchIds);
    }

    public static SimulatorProperties defaults() {
        return new SimulatorProperties(null, null, null, null, null, null, null, null);
    }

    public boolean isAllowed(String matchId) { return allowedMatchIds.contains(matchId); }
}
