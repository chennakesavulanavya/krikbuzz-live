package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import org.junit.jupiter.api.Test;

class TickPolicyTest {
    static final long MS = 1_000_000L;
    final TickPolicy p = new TickPolicy(2000 * MS, 250 * MS, 30_000 * MS);

    @Test void aQuickTickStaysOnTheIntervalGridWithoutDrift() {
        long start = 0;
        for (int i = 1; i <= 100; i++) {
            long next = p.nextStart(start, start + 10 * MS, 0);
            assertEquals(start + 2000 * MS, next);
            start = next;
        }
        assertEquals(200_000 * MS, start);
    }

    @Test void anOverrunSkipsTheMissedSlotsAndWaitsTheMinimumGap() {
        assertEquals(5250 * MS, p.nextStart(0, 5000 * MS, 0), "5 s tick: next start is completion + 250 ms, slots at 2 s and 4 s are skipped");
        assertEquals(2250 * MS, p.nextStart(0, 2000 * MS, 0), "2 s tick");
        assertEquals(2000 * MS, p.nextStart(0, 1500 * MS, 0), "1.5 s tick keeps the grid");
        assertEquals(2000 * MS, p.nextStart(0, 1750 * MS, 0), "exactly the boundary");
    }

    @Test void nextStartIsNeverEarlierThanCompletionPlusMinGapAndNeverEarlierThanTheGrid() {
        Random r = new Random(7);
        for (int i = 0; i < 100_000; i++) {
            long start = r.nextInt(1_000_000) * MS, dur = r.nextInt(20_000) * MS, end = start + dur;
            int failures = r.nextInt(8);
            long next = p.nextStart(start, end, failures);
            assertTrue(next >= end + 250 * MS, "gap after completion");
            assertTrue(next >= start + 2000 * MS, "grid");
            if (failures > 0) assertTrue(next >= end + p.backoff(failures));
        }
    }

    @Test void backoffDoublesFromTwiceTheIntervalAndIsCappedAtThirtySeconds() {
        assertEquals(2000 * MS, p.backoff(0));
        assertEquals(4000 * MS, p.backoff(1));
        assertEquals(8000 * MS, p.backoff(2));
        assertEquals(16_000 * MS, p.backoff(3));
        assertEquals(30_000 * MS, p.backoff(4));
        assertEquals(30_000 * MS, p.backoff(5));
        assertEquals(30_000 * MS, p.backoff(1_000_000));
    }

    @Test void aFailureBackoffNeverShortensTheNormalSpacing() {
        assertEquals(4000 * MS, p.nextStart(0, 0, 1));
        assertEquals(10_000 * MS + 30_000 * MS, p.nextStart(0, 10_000 * MS, 9));
    }

    @Test void propertiesAreValidatedAndDefaultToTheApprovedValues() {
        SimulatorProperties d = SimulatorProperties.defaults();
        assertEquals(2000, d.intervalMs());
        assertEquals(java.util.List.of("demo"), d.allowedMatchIds());
        assertEquals(250, d.minGapMs());
        assertEquals(30_000, d.backoffCapMs());
        assertEquals(5, d.invalidBallStopThreshold());
        assertEquals(20, d.unexpectedErrorStopThreshold());
        assertTrue(d.isAllowed("demo"));
        assertFalse(d.isAllowed("other"));
        for (int bad : new int[] {499, 3001, 0, -1}) {
            assertThrows(IllegalStateException.class, () -> new SimulatorProperties(bad, null, null, null, null, null, null, null), "interval " + bad);
        }
        new SimulatorProperties(500, null, 100, null, null, null, null, null);
        new SimulatorProperties(3000, null, null, null, null, null, null, null);
        assertThrows(IllegalStateException.class, () -> new SimulatorProperties(2000, null, 2000, null, null, null, null, null));
        assertThrows(IllegalStateException.class, () -> new SimulatorProperties(2000, null, null, 1000, null, null, null, null));
        assertThrows(IllegalStateException.class, () -> new SimulatorProperties(2000, null, null, null, 0, null, null, null));
        assertThrows(IllegalStateException.class, () -> new SimulatorProperties(2000, java.util.List.of("bad id!"), null, null, null, null, null, null));
    }
}
