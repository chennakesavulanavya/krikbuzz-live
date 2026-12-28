package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Random;
import live.krikbuzz.match.InningsCompleteException;
import live.krikbuzz.match.InvalidBallException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.ResponseStatusException;

/** Error and recovery policy (approved D13a). Deterministic: manual clock and scheduler. */
class MatchSimulatorFailurePolicyTest {
    static final long MS = ManualTime.MS;

    private static RuntimeException db() { return new DataAccessResourceFailureException("connection refused"); }

    @Test void databaseFailuresBackOffFourEightSixteenThenThirtySecondsAndNeverStopTheJob() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> db();
        f.sim.start(SimFixture.ID);
        f.runForMs(600_000);
        List<Long> starts = f.startsMs;
        assertEquals(0L, starts.get(0));
        long[] expectedGaps = {4010, 8010, 16_010, 30_010, 30_010, 30_010};          // 10 ms tick + backoff from the end of the tick
        for (int i = 0; i < expectedGaps.length; i++) {
            assertEquals(expectedGaps[i], starts.get(i + 1) - starts.get(i), "gap " + i);
        }
        assertTrue(f.status().running(), "database errors never stop the job");
        assertTrue(starts.size() < 30, "backoff bounds the retry rate: " + starts.size() + " attempts in 10 minutes");
        assertEquals("DATABASE", f.status().lastErrorCategory());
        assertEquals(starts.size(), f.status().consecutiveFailures());
    }

    @Test void aLongOutageNeverStopsAndRecoveryReturnsToTheNormalCadence() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> i < 100 ? db() : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(100 * 31_000L);
        assertTrue(f.status().running());
        assertEquals(0, f.status().consecutiveFailures(), "first success resets the failure count");
        assertNull(f.status().lastErrorCategory());
        assertNull(f.status().stoppedReason());
        int n = f.startsMs.size();
        assertTrue(n > 100);
        long before = f.startsMs.get(n - 1);
        long gapAfter = before - f.startsMs.get(n - 2);
        assertEquals(2000, gapAfter, "back on the two-second grid");
    }

    @Test void transactionAndReadFailuresAreTransientToo() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> i == 0 ? new CannotCreateTransactionException("pool exhausted") : null;
        f.scoreFailure = i -> i == 1 ? db() : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(60_000);
        assertTrue(f.status().running());
        assertEquals(0, f.status().consecutiveFailures());
        assertTrue(f.status().ballsGenerated() > 5);
    }

    @Test void fourInvalidDeliveriesInARowDoNotStopButFiveDo() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> i < 4 ? new InvalidBallException("generator bug") : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(120_000);
        assertTrue(f.status().running(), "a success after four failures resets the streak");
        assertEquals(0, f.status().consecutiveFailures());

        SimFixture g = new SimFixture();
        g.recordFailure = i -> new InvalidBallException("generator bug");
        g.sim.start(SimFixture.ID);
        g.runForMs(600_000);
        SimulationStatus s = g.status();
        assertFalse(s.running());
        assertEquals("GENERATOR_FAULT", s.stoppedReason());
        assertEquals("INVALID_BALL", s.lastErrorCategory());
        assertEquals(5, g.startsMs.size(), "exactly five attempts, then no more");
        assertEquals(0, g.time.pending());
    }

    @Test void nineteenUnexpectedFailuresKeepRunningTwentyStopWithUnexpectedError() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> i < 19 ? new IllegalStateException("weird") : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(3_600_000);
        assertTrue(f.status().running());
        assertEquals(0, f.status().consecutiveFailures());

        SimFixture g = new SimFixture();
        g.recordFailure = i -> new IllegalStateException("weird");
        g.sim.start(SimFixture.ID);
        g.runForMs(3_600_000);
        assertFalse(g.status().running());
        assertEquals("UNEXPECTED_ERROR", g.status().stoppedReason());
        assertEquals(20, g.startsMs.size());
    }

    @Test void aStreakOfOneKindIsInterruptedByADifferentKindAndBySuccess() {
        SimFixture f = new SimFixture();
        // 4 invalid, 1 database, then 4 invalid: the database error breaks the invalid streak, so the job survives
        f.recordFailure = i -> i < 4 || (i >= 5 && i < 9) ? new InvalidBallException("x") : i == 4 ? db() : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(600_000);
        assertTrue(f.status().running());
    }

    @Test void aMissingMatchStopsTheJobImmediately() {
        SimFixture f = new SimFixture();
        f.scoreFailure = i -> i == 2 ? new ResponseStatusException(HttpStatus.NOT_FOUND, "Match not found: demo") : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(60_000);
        assertEquals(3, f.startsMs.size());
        SimulationStatus s = f.status();
        assertFalse(s.running());
        assertEquals("MATCH_MISSING", s.stoppedReason());
        assertEquals(0, f.time.pending());
    }

    @Test void benignRacesBelowTheThresholdDoNotBackOffAndAtTheThresholdTheyDo() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> i < 4 ? new InningsCompleteException("raced a manual ball") : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(8010);
        assertEquals(List.of(0L, 2000L, 4000L, 6000L, 8000L), f.startsMs, "four races: still on the grid, no backoff");
        SimulationStatus s = f.status();
        assertEquals(4, s.raceSkips());
        assertEquals(0, s.consecutiveFailures());
        assertEquals(1, s.ballsGenerated(), "the fifth tick (8 s) succeeded: one ball");

        SimFixture g = new SimFixture();
        g.recordFailure = i -> i < 5 ? new InningsCompleteException("persistent") : null;
        g.sim.start(SimFixture.ID);
        g.runForMs(8010);
        assertEquals(5, g.startsMs.size());
        g.runForMs(4000);                                             // the fifth race is a failure: 4 s backoff from its end (8.01 s)
        assertEquals(6, g.startsMs.size(), "sixth attempt only after the backoff");
        assertEquals(12_010L, g.startsMs.get(5));
        assertEquals(0, g.status().consecutiveFailures(), "and the sixth succeeded");
        assertTrue(g.status().running());
    }

    @Test void thereIsNeverAnImmediateRetry() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> db();
        f.sim.start(SimFixture.ID);
        f.runForMs(1);
        assertEquals(1, f.startsMs.size());
        f.runForMs(3999);                                             // 4 s of backoff: nothing may run in between
        assertEquals(1, f.startsMs.size(), "no retry within the backoff window");
    }

    @Test void fuzzedFailuresNeverOverlapNeverRunBackToBackAndNeverKillAJobThatShouldSurvive() {
        SimFixture f = new SimFixture();
        Random r = new Random(99);
        f.durationFn = i -> (long) r.nextInt(3000);
        f.recordFailure = i -> {
            int x = r.nextInt(10);
            return x < 3 ? db() : x == 3 ? new InningsCompleteException("race") : null;
        };
        f.sim.start(SimFixture.ID);
        f.runForMs(20_000_000L);
        assertTrue(f.status().running(), "transient database errors and races never stop a job");
        assertTrue(f.startsMs.size() > 1000);
        for (int i = 1; i < f.startsMs.size(); i++) {
            assertTrue(f.startsMs.get(i) >= f.endsMs.get(i - 1) + 250, "tick " + i + " started too early: no overlap, no back-to-back");
        }
    }

    @Test void theStatusNeverExposesExceptionMessages() throws Exception {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> new DataAccessResourceFailureException("could not connect to jdbc:postgresql://secret-host:5432/db password=hunter2");
        f.sim.start(SimFixture.ID);
        f.runForMs(5000);
        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(f.status());
        assertEquals("DATABASE", f.status().lastErrorCategory());
        assertFalse(json.contains("secret-host"));
        assertFalse(json.contains("hunter2"));
        assertFalse(json.contains("jdbc"));
        assertFalse(json.contains("connection"));
    }

    @Test void everyDeliveryGoesThroughBallServiceRecord() {
        SimFixture f = new SimFixture();
        f.sim.start(SimFixture.ID);
        f.runForMs(10_000);
        f.svc.recordedMatches.forEach(m -> assertEquals("demo", m));
        assertEquals(f.status().ballsGenerated(), f.svc.recorded.size());
        assertEquals(6, f.svc.recorded.size());
    }
}
