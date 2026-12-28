package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import live.krikbuzz.match.StubBallService;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** S1–S7 of the approved plan plus lifecycle and shutdown. Deterministic: a manual clock and scheduler, no sleeping. */
class MatchSimulatorLifecycleTest {

    @Test void s1_aQuickTickRunsExactlyOnTheTwoSecondGrid() {
        SimFixture f = new SimFixture();
        f.sim.start(SimFixture.ID);
        f.runForMs(10_000);
        assertEquals(List.of(0L, 2000L, 4000L, 6000L, 8000L, 10_000L), f.startsMs);
        assertEquals(6, f.status().ballsGenerated());
    }

    @Test void s2_aFiveSecondTickSkipsMissedSlotsAndNeverRunsBackToBack() {
        SimFixture f = new SimFixture();
        f.durationMs = 5000;
        f.sim.start(SimFixture.ID);
        f.runForMs(60_000);
        assertEquals(List.of(0L, 5250L, 10_500L, 15_750L), f.startsMs.subList(0, 4), "start, completion + 250 ms, ...");
        assertTrue(f.startsMs.size() <= 12, "no catch-up burst: " + f.startsMs.size() + " ticks in 60 s");
        for (int i = 1; i < f.startsMs.size(); i++) {
            assertTrue(f.startsMs.get(i) >= f.endsMs.get(i - 1) + 250, "tick " + i + " started before the minimum gap after the previous ended");
        }
    }

    @Test void s3_slowButNotOverdueTicksKeepTheGridOrShiftByTheMinimumGap() {
        SimFixture f = new SimFixture();
        f.durationMs = 1500;
        f.sim.start(SimFixture.ID);
        f.runForMs(4500);
        assertEquals(List.of(0L, 2000L, 4000L), f.startsMs);

        SimFixture g = new SimFixture();
        g.durationMs = 2000;
        g.sim.start(SimFixture.ID);
        g.runForMs(7000);
        assertEquals(List.of(0L, 2250L, 4500L, 6750L), g.startsMs);
    }

    @Test void s4_successfulDeliveriesAreNeverMoreThanThreeSecondsApartWhileTicksFinishWithinOneSecond() {
        SimFixture f = new SimFixture();
        Random r = new Random(2026);
        f.durationFn = i -> (long) r.nextInt(1001);                   // 0..1000 ms, including the worst case
        f.sim.start(SimFixture.ID);
        f.runForMs(10_000L * 2000L);                                  // 10,000 ticks of virtual time
        assertTrue(f.successEndsMs.size() >= 9_999, "ticks: " + f.successEndsMs.size());
        long max = 0;
        for (int i = 1; i < f.successEndsMs.size(); i++) max = Math.max(max, f.successEndsMs.get(i) - f.successEndsMs.get(i - 1));
        assertTrue(max <= 3000, "largest gap between successful deliveries was " + max + " ms");
        assertTrue(max > 2000, "the test must actually exercise the worst case, max gap " + max);
    }

    @Test void s5_aThrowingTickStillRearmsAndTheFailureIsBackedOff() {
        SimFixture f = new SimFixture();
        f.recordFailure = i -> i == 1 ? new IllegalStateException("boom") : null;
        f.sim.start(SimFixture.ID);
        f.runForMs(8010);
        assertEquals(List.of(0L, 2000L, 6010L, 8010L), f.startsMs, "tick 1 fails at 2.0 s; backoff 4 s from its end (2.01 s); then the grid resumes");
        assertTrue(f.status().running());
    }

    @Test void s6_duplicateStartSchedulesOneTimerAndStopStartCreatesAFreshJob() {
        SimFixture f = new SimFixture();
        SimulationStatus a = f.sim.start(SimFixture.ID);
        SimulationStatus b = f.sim.start(SimFixture.ID);
        assertTrue(a.running() && b.running());
        assertEquals(a.startedAt(), b.startedAt(), "second start returns the same job");
        assertEquals(1, f.time.scheduledEver());
        assertEquals(1, f.time.pending());

        SimulationStatus s = f.sim.stop(SimFixture.ID);
        assertFalse(s.running());
        assertEquals("STOPPED_BY_ADMIN", s.stoppedReason());
        assertEquals(0, f.time.pending(), "stop cancels the pending timer");
        assertEquals(s, f.sim.stop(SimFixture.ID), "stop is idempotent");
        f.runForMs(10_000);
        assertTrue(f.startsMs.isEmpty(), "a stopped job never ticks");

        SimulationStatus c = f.sim.start(SimFixture.ID);
        assertTrue(c.running());
        assertNull(c.stoppedReason());
        assertEquals(2, f.time.scheduledEver());
        f.runForMs(2000);
        assertFalse(f.startsMs.isEmpty());
    }

    @Test void s6b_twentyConcurrentStartsCreateExactlyOneJob() throws Exception {
        SimFixture f = new SimFixture();
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<SimulationStatus>> out = new ArrayList<>();
        for (int i = 0; i < 20; i++) out.add(pool.submit(() -> { go.await(); return f.sim.start(SimFixture.ID); }));
        go.countDown();
        List<java.time.Instant> started = new ArrayList<>();
        for (Future<SimulationStatus> s : out) started.add(s.get(10, TimeUnit.SECONDS).startedAt());
        pool.shutdownNow();
        assertEquals(1, f.time.scheduledEver(), "one timer");
        assertEquals(1, started.stream().distinct().count(), "one job");
    }

    @Test void s6c_startVersusStopRaceNeverLeavesARunningJobWithoutATimerOrATimerWithoutAJob() throws Exception {
        for (int round = 0; round < 200; round++) {
            SimFixture f = new SimFixture();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<?> a = pool.submit(() -> { go.await(); f.sim.start(SimFixture.ID); return null; });
            Future<?> b = pool.submit(() -> { go.await(); f.sim.stop(SimFixture.ID); return null; });
            go.countDown();
            a.get(10, TimeUnit.SECONDS); b.get(10, TimeUnit.SECONDS);
            pool.shutdownNow();
            SimulationStatus s = f.status();
            if (s.running()) assertEquals(1, f.time.pending(), "running job must have its timer");
            else assertEquals(0, f.time.pending(), "stopped job must not keep a timer");
        }
    }

    @Test void s7_aStaleTimerOfAStoppedJobDoesNothing() {
        SimFixture f = new SimFixture();
        f.sim.start(SimFixture.ID);
        f.sim.stop(SimFixture.ID);
        f.time.forceRunScheduled(0);                                   // the cancelled timer fires anyway
        assertTrue(f.startsMs.isEmpty());
        assertTrue(f.svc.recorded.isEmpty());
        assertEquals(0, f.time.pending(), "and it did not re-arm");

        // a replaced job's old timer must not drive the new job
        f.sim.start(SimFixture.ID);
        f.sim.stop(SimFixture.ID);
        f.sim.start(SimFixture.ID);
        f.time.forceRunScheduled(1);                                   // stale timer of the second (stopped) job
        assertTrue(f.startsMs.isEmpty());
        assertEquals(1, f.time.pending(), "only the live job's timer remains");
    }

    @Test void rollingInnings_theNextDeliveryOfACompleteInningsCarriesTheNextInningsNumber() {
        SimFixture f = new SimFixture();
        f.sim.start(SimFixture.ID);
        f.runForMs(0);
        assertNull(f.inputs.get(0).innings(), "innings in progress: no explicit innings");
        for (int innings = 1; innings <= 4; innings++) {
            f.innings = innings; f.complete = true;
            int before = f.inputs.size();
            f.runForMs(2000);
            assertEquals(innings + 1, f.inputs.get(before).innings(), "after innings " + innings + " the next ball starts innings " + (innings + 1));
            assertEquals("Batter 1", f.inputs.get(before).batter(), "a fresh innings starts with the first batter");
        }
        f.complete = false; f.innings = 5; f.wickets = 3; f.legalBalls = 13;
        int before = f.inputs.size();
        f.runForMs(2000);
        assertNull(f.inputs.get(before).innings());
        assertEquals("Batter 4", f.inputs.get(before).batter());
        assertEquals("Bowler 3", f.inputs.get(before).bowler());
    }

    @Test void startAndStopRespectTheAllowListAndMissingMatches() {
        SimFixture f = new SimFixture();
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> f.sim.start("other"));
        assertEquals(400, e.getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> f.sim.stop("other")).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> f.sim.status("other")).getStatusCode().value());
        assertEquals(0, f.time.scheduledEver(), "a rejected start schedules nothing");

        f.svc.scoreFn = id -> { throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Match not found: " + id); };
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> f.sim.start("demo")).getStatusCode().value());
    }

    @Test void aNeverStartedMatchReportsNotRunning() {
        SimFixture f = new SimFixture();
        SimulationStatus s = f.status();
        assertFalse(s.running());
        assertEquals(0, s.ballsGenerated());
        assertNull(s.startedAt());
        assertNull(s.stoppedReason());
        assertEquals(2000, s.intervalMs());
    }

    @Test void independentMatchesHaveIndependentJobs() {
        SimulatorProperties two = new SimulatorProperties(2000, List.of("a", "b"), null, null, null, null, null, null);
        SimFixture f = new SimFixture(two);
        f.sim.start("a");
        f.sim.start("b");
        assertEquals(2, f.time.pending());
        f.sim.stop("a");
        assertTrue(f.sim.status("b").running());
        assertFalse(f.sim.status("a").running());
        f.runForMs(2000);
        assertEquals(List.of("b", "b"), f.svc.recordedMatches, "only b ticks, at 0 and 2 s");
    }

    @Test void shutdownStopsEveryJobAndNoTimerSurvives() {
        SimFixture f = new SimFixture();
        f.sim.start(SimFixture.ID);
        f.sim.shutdown();
        assertEquals(0, f.time.pending());
        assertFalse(f.status().running());
        f.runForMs(10_000);
        assertTrue(f.startsMs.isEmpty());
    }

    @Test void shuttingDownTheProductionSimulatorEndsItsRealWorkerThreadAndStopsTheJob() throws Exception {
        StubBallService svc = new StubBallService();
        java.util.concurrent.atomic.AtomicReference<Thread> worker = new java.util.concurrent.atomic.AtomicReference<>();
        CountDownLatch ticked = new CountDownLatch(1);
        svc.scoreFn = id -> StubBallService.view(id, 1, 0, 0, 20, 0);
        svc.recordFn = (id, in) -> { worker.set(Thread.currentThread()); ticked.countDown(); return StubBallService.ball(id, 1, 1, in); };
        MatchSimulator sim = new MatchSimulator(svc, SimulatorProperties.defaults());        // production constructor: real executor
        sim.start("demo");
        assertTrue(ticked.await(10, TimeUnit.SECONDS), "the first tick runs immediately on the real executor");
        assertTrue(worker.get().getName().startsWith("match-simulator-"));
        assertTrue(worker.get().isDaemon());
        sim.shutdown();                                                                       // what @PreDestroy runs
        worker.get().join(10_000);
        assertFalse(worker.get().isAlive(), "the real worker thread must end at shutdown");
        assertFalse(sim.status("demo").running());
        assertEquals(1, svc.recorded.size(), "nothing ticked after the immediate first tick: the 2 s timer was cancelled");
    }

    @Test void theExecutorSchedulerRunsOnceAfterTheDelayRefusesWorkAfterCloseAndLeavesNoThread() throws Exception {
        ExecutorTickScheduler s = new ExecutorTickScheduler(1);
        CountDownLatch ran = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Thread> worker = new java.util.concurrent.atomic.AtomicReference<>();
        s.schedule(() -> { worker.set(Thread.currentThread()); ran.countDown(); }, 0);
        assertTrue(ran.await(5, TimeUnit.SECONDS));

        AtomicBoolean farFuture = new AtomicBoolean();
        TickScheduler.Handle h = s.schedule(() -> farFuture.set(true), TimeUnit.HOURS.toNanos(1));
        assertNotNull(h);
        long closeStart = System.nanoTime();
        s.close();
        assertTrue((System.nanoTime() - closeStart) < 3_000_000_000L, "close() must not wait for delayed tasks that will never be allowed to run");
        assertTrue(s.isTerminated(), "close() terminates the executor");
        assertFalse(farFuture.get(), "a pending delayed task does not run after shutdown");
        s.schedule(() -> farFuture.set(true), 0).cancel();              // inert, no exception
        assertFalse(farFuture.get());
        worker.get().join(5000);
        assertFalse(worker.get().isAlive(), "the simulator worker thread ends with close()");
        assertTrue(worker.get().isDaemon());
    }
}
