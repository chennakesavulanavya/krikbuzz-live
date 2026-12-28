package live.krikbuzz.match.simulator;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import live.krikbuzz.match.Ball;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.InningsCompleteException;
import live.krikbuzz.match.InvalidBallException;
import live.krikbuzz.match.Score;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Generates deliveries for allow-listed matches (by default only {@code demo}). Every delivery goes through
 * {@link BallService#record}: this class has no repository, no SQL and no WebSocket dependency, so sequence allocation,
 * cricket validation, innings progression and persistence stay in the one existing code path, and the WebSocket layer
 * delivers whatever the database has committed.
 *
 * <p>One {@link Job} per match; start/stop are idempotent. Timing is a self-re-arming one-shot task
 * (see {@link TickPolicy}): missed ticks are skipped, ticks never overlap or run back-to-back.
 *
 * <p>Rolling innings: when the latest innings is complete the next delivery carries {@code innings = latest + 1}; the
 * sequence is never reset. The state is in memory only: after an application restart nothing is running until an admin
 * starts it again. Single-instance design (two instances would each run a job).
 */
@Service
public class MatchSimulator {
    private static final Logger log = LoggerFactory.getLogger(MatchSimulator.class);

    /** Sanitised, fixed vocabulary exposed through the status API. */
    static final String RACE = "RACE", INVALID_BALL = "INVALID_BALL", DATABASE = "DATABASE", UNEXPECTED = "UNEXPECTED",
            MATCH_MISSING = "MATCH_MISSING";
    static final String STOPPED_BY_ADMIN = "STOPPED_BY_ADMIN", GENERATOR_FAULT = "GENERATOR_FAULT",
            UNEXPECTED_ERROR = "UNEXPECTED_ERROR";

    private enum Outcome { SUCCESS, RACE, INVALID, MATCH_MISSING, TRANSIENT, UNEXPECTED }

    private final BallService ballService;
    private final SimulatorProperties props;
    private final TickScheduler scheduler;
    private final LongSupplier clock;
    private final TickPolicy policy;
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorTickScheduler owned;

    @Autowired
    public MatchSimulator(BallService ballService, SimulatorProperties props) {
        this(ballService, props, new ExecutorTickScheduler(props.allowedMatchIds().size()), System::nanoTime, true);
    }

    /** Test seam: injected scheduler and monotonic clock. */
    MatchSimulator(BallService ballService, SimulatorProperties props, TickScheduler scheduler, LongSupplier clock) {
        this(ballService, props, scheduler, clock, false);
    }

    private MatchSimulator(BallService ballService, SimulatorProperties props, TickScheduler scheduler, LongSupplier clock,
            boolean ownsScheduler) {
        this.ballService = ballService;
        this.props = props;
        this.scheduler = scheduler;
        this.clock = clock;
        this.policy = TickPolicy.of(props);
        this.owned = ownsScheduler ? (ExecutorTickScheduler) scheduler : null;
    }

    // ------------------------------------------------------------------ public API

    /** Idempotent: an already running job is returned unchanged. At most one job per match, decided atomically. */
    public SimulationStatus start(String matchId) {
        BallService.ScoreView view = checked(matchId);
        Job[] created = new Job[1];
        Job job = jobs.compute(matchId, (id, old) -> {
            if (old != null && old.running()) return old;
            created[0] = new Job(id, props.seed() == null ? System.nanoTime() : props.seed());
            return created[0];
        });
        if (created[0] != null) {
            log.info("simulator started for match {} (interval {} ms)", matchId, props.intervalMs());
            arm(job, 0);
        }
        return statusOf(matchId, view, job);
    }

    /** Idempotent: stopping a stopped or never-started job is not an error. */
    public SimulationStatus stop(String matchId) {
        BallService.ScoreView view = checked(matchId);
        Job job = jobs.get(matchId);
        if (job != null && job.stopWith(STOPPED_BY_ADMIN)) log.info("simulator stopped for match {} by an administrator", matchId);
        return statusOf(matchId, view, job);
    }

    public SimulationStatus status(String matchId) {
        BallService.ScoreView view = checked(matchId);
        return statusOf(matchId, view, jobs.get(matchId));
    }

    @PreDestroy
    void shutdown() {
        jobs.values().forEach(j -> j.stopWith("SHUTDOWN"));
        if (owned != null) owned.close();
    }

    // ------------------------------------------------------------------ validation and status

    /** 404 for an unknown match first, then 400 for a match that may not be simulated. */
    private BallService.ScoreView checked(String matchId) {
        BallService.ScoreView view = ballService.score(matchId);
        if (!props.isAllowed(matchId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Match " + matchId + " is not allowed to be simulated");
        }
        return view;
    }

    private SimulationStatus statusOf(String matchId, BallService.ScoreView view, Job job) {
        Score cur = view.current();
        if (job == null) {
            return new SimulationStatus(matchId, false, props.intervalMs(), 0, cur.innings(), view.lastSeq(), null, 0, 0, 0, null, null);
        }
        return new SimulationStatus(matchId, job.running(), props.intervalMs(), job.generated.get(), cur.innings(), view.lastSeq(),
                job.startedAt, job.consecutiveFailures, job.raceSkips.get(), job.lateTicks.get(), job.lastErrorCategory, job.stoppedReason);
    }

    // ------------------------------------------------------------------ scheduling

    private boolean isActive(Job job) { return job.running() && jobs.get(job.matchId) == job; }

    private void arm(Job job, long delayNanos) {
        synchronized (job) {
            if (!job.running()) return;
            job.timer = scheduler.schedule(() -> tick(job), delayNanos);
        }
    }

    private void tick(Job job) {
        if (!isActive(job)) return;
        long start = clock.getAsLong();
        Outcome outcome;
        Throwable error = null;
        try {
            runOnce(job);
            outcome = Outcome.SUCCESS;
        } catch (InningsCompleteException e) {
            outcome = Outcome.RACE; error = e;
        } catch (InvalidBallException e) {
            outcome = Outcome.INVALID; error = e;
        } catch (ResponseStatusException e) {
            outcome = e.getStatusCode().value() == 404 ? Outcome.MATCH_MISSING : Outcome.UNEXPECTED; error = e;
        } catch (DataAccessException | TransactionException e) {
            outcome = Outcome.TRANSIENT; error = e;
        } catch (Throwable e) {                       // a throwing tick must never silently end the job
            outcome = Outcome.UNEXPECTED; error = e;
        }
        long end = clock.getAsLong();
        if (end - start > policy.intervalNanos() / 2 && job.lateTicks.incrementAndGet() % 10 == 1) {
            log.warn("simulator {}: tick took {} ms (interval {} ms)", job.matchId, (end - start) / 1_000_000, props.intervalMs());
        }
        if (!record(job, outcome, error)) return;      // job stopped itself
        if (!isActive(job)) return;
        long next = policy.nextStart(start, end, job.consecutiveFailures);
        arm(job, next - clock.getAsLong());
    }

    private void runOnce(Job job) {
        BallService.ScoreView view = ballService.score(job.matchId);    // 404 if the match disappeared
        Score cur = view.current();
        boolean rollover = cur.complete();
        BallInput in = rollover
                ? job.generator.next(0, 0, cur.innings() + 1)
                : job.generator.next(cur.wickets(), cur.legalBalls(), null);
        Ball b = ballService.record(job.matchId, in);
        job.generated.incrementAndGet();
        job.lastSeq = b.getSeq();
    }

    /** Updates the failure counters; returns false if the job stopped itself. */
    private boolean record(Job job, Outcome outcome, Throwable error) {
        switch (outcome) {
            case SUCCESS -> {
                if (job.consecutiveFailures > 0) {
                    log.info("simulator {}: recovered after {} failed tick(s)", job.matchId, job.consecutiveFailures);
                }
                job.consecutiveFailures = 0; job.raceStreak = 0; job.invalidStreak = 0; job.unexpectedStreak = 0;
                job.lastErrorCategory = null;
            }
            case RACE -> {
                job.raceSkips.incrementAndGet();
                job.invalidStreak = 0; job.unexpectedStreak = 0;
                job.lastErrorCategory = RACE;
                if (++job.raceStreak >= props.raceWarnThreshold()) {
                    job.consecutiveFailures++;
                    logFailure(job, RACE, error);
                }
            }
            case INVALID -> {
                job.raceStreak = 0; job.unexpectedStreak = 0;
                job.consecutiveFailures++;
                job.lastErrorCategory = INVALID_BALL;
                logFailure(job, INVALID_BALL, error);
                if (++job.invalidStreak >= props.invalidBallStopThreshold()) {
                    log.error("simulator {}: stopped after {} consecutive invalid deliveries (generator fault)", job.matchId, job.invalidStreak);
                    job.stopWith(GENERATOR_FAULT);
                    return false;
                }
            }
            case MATCH_MISSING -> {
                job.lastErrorCategory = MATCH_MISSING;
                log.error("simulator {}: match no longer exists, stopping", job.matchId);
                job.stopWith(MATCH_MISSING);
                return false;
            }
            case TRANSIENT -> {
                job.raceStreak = 0; job.invalidStreak = 0; job.unexpectedStreak = 0;
                job.consecutiveFailures++;
                job.lastErrorCategory = DATABASE;
                logFailure(job, DATABASE, error);                      // never stops the job: it backs off and recovers
            }
            case UNEXPECTED -> {
                job.raceStreak = 0; job.invalidStreak = 0;
                job.consecutiveFailures++;
                job.lastErrorCategory = UNEXPECTED;
                logFailure(job, UNEXPECTED, error);
                if (++job.unexpectedStreak >= props.unexpectedErrorStopThreshold()) {
                    log.error("simulator {}: stopped after {} consecutive unexpected failures", job.matchId, job.unexpectedStreak);
                    job.stopWith(UNEXPECTED_ERROR);
                    return false;
                }
            }
        }
        return true;
    }

    /** First failure of a streak, then every tenth, so a long outage cannot flood the log. */
    private void logFailure(Job job, String category, Throwable error) {
        int n = job.consecutiveFailures;
        if (n == 1 || n % 10 == 0) {
            // Only the exception class at WARN: messages of driver/pool exceptions can carry connection details.
            log.warn("simulator {}: {} (consecutive failures {}, next attempt backs off) [{}]", job.matchId, category, n,
                    error == null ? "-" : error.getClass().getSimpleName());
        }
        if (error != null) log.debug("simulator {}: failure detail", job.matchId, error);
    }

    // ------------------------------------------------------------------ job state

    static final class Job {
        final String matchId;
        final Instant startedAt = Instant.now();
        final DeliveryGenerator generator;
        final AtomicLong generated = new AtomicLong(), raceSkips = new AtomicLong(), lateTicks = new AtomicLong();
        volatile long lastSeq;
        volatile int consecutiveFailures;
        volatile String lastErrorCategory, stoppedReason;
        // below: touched only by the single tick running at a time
        int raceStreak, invalidStreak, unexpectedStreak;
        TickScheduler.Handle timer;
        private volatile boolean cancelled;

        Job(String matchId, long seed) { this.matchId = matchId; this.generator = new DeliveryGenerator(seed); }

        boolean running() { return !cancelled; }

        /** Idempotent; returns true only for the call that actually stopped the job. */
        synchronized boolean stopWith(String reason) {
            if (cancelled) return false;
            cancelled = true;
            stoppedReason = reason;
            if (timer != null) timer.cancel();
            return true;
        }
    }
}
