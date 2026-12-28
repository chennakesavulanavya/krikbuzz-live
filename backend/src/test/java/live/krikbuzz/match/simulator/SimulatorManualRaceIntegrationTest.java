package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import live.krikbuzz.match.Ball;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.InningsCompleteException;
import live.krikbuzz.match.InvalidBallException;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import live.krikbuzz.match.Score;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Manual admin recording racing the simulator across one-over innings (D7: manual recording stays allowed). */
// Own context (own properties): close it after the class so its connection pool is released. Cached contexts each hold a Hikari
// pool; on PostgreSQL (max_connections 100) too many cached pools starve later test classes ("too many clients already").
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@ActiveProfiles("test")
class SimulatorManualRaceIntegrationTest {
    static final String MATCH = "mr-" + UUID.randomUUID().toString().substring(0, 8);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("krikbuzz.simulator.allowed-match-ids", () -> MATCH);
        r.add("krikbuzz.simulator.interval-ms", () -> "500");      // the fastest allowed: maximum contention
    }

    @Autowired MatchRepository matches;
    @Autowired BallService service;
    @Autowired MatchSimulator simulator;

    @Test void manualRecordingAndSimulatorTicksInterleaveWithoutGapsDuplicatesOrASpuriousStop() throws Exception {
        matches.save(new Match(MATCH, "A", "B", 1));
        simulator.start(MATCH);
        AtomicInteger manualOk = new AtomicInteger(), manualRaces = new AtomicInteger();
        List<Throwable> unexpected = new CopyOnWriteArrayList<>();
        List<Thread> writers = new ArrayList<>();
        long end = System.nanoTime() + 25_000_000_000L;
        for (int t = 0; t < 2; t++) {
            Thread w = new Thread(() -> {
                while (System.nanoTime() < end) {
                    try {
                        Score cur = service.score(MATCH).current();
                        service.record(MATCH, new BallInput(cur.complete() ? cur.innings() + 1 : null, "Manual Bat", "Manual Bowl", 1, null, null, null, null, null));
                        manualOk.incrementAndGet();
                    } catch (InningsCompleteException | InvalidBallException expected) {
                        manualRaces.incrementAndGet();                         // lost a race at an innings boundary: allowed
                    } catch (Throwable other) {
                        unexpected.add(other);
                    }
                    try { Thread.sleep(200); } catch (InterruptedException e) { return; }
                }
            }, "manual-writer-" + t);
            writers.add(w);
            w.start();
        }
        for (Thread w : writers) w.join(60_000);
        SimulationStatus live = simulator.status(MATCH);
        simulator.stop(MATCH);
        Thread.sleep(1500);                                              // lets a tick that was already running finish; nothing new may start
        SimulationStatus status = simulator.status(MATCH);
        assertFalse(status.running());
        assertEquals("STOPPED_BY_ADMIN", status.stoppedReason());

        assertTrue(unexpected.isEmpty(), "manual writers saw unexpected failures: " + unexpected);
        assertTrue(live.running(), "the simulator must survive races with manual recording");
        assertNull(live.stoppedReason());
        assertTrue(live.consecutiveFailures() < 5, "consecutive failures " + live.consecutiveFailures());

        List<Ball> all = service.since(MATCH, 0, 1000);
        assertEquals(all.size(), service.score(MATCH).lastSeq());
        int manual = 0, simulated = 0, maxInnings = 1;
        int[] legal = new int[2000];
        for (int i = 0; i < all.size(); i++) {
            Ball b = all.get(i);
            assertEquals(i + 1, b.getSeq(), "gapless, no duplicates");
            if (b.getBatter().startsWith("Manual")) manual++; else simulated++;
            if (b.isLegal()) legal[b.getInnings()]++;
            maxInnings = Math.max(maxInnings, b.getInnings());
            if (i > 0) assertTrue(b.getInnings() >= all.get(i - 1).getInnings());
        }
        for (int i = 1; i <= maxInnings; i++) assertTrue(legal[i] <= 6, "innings " + i + " has " + legal[i] + " legal balls");
        assertEquals(manualOk.get(), manual, "every successful manual ball is stored exactly once");
        assertEquals(status.ballsGenerated(), simulated, "every simulated ball is stored exactly once");
        assertTrue(manual > 20 && simulated > 20, "both producers really ran: manual " + manual + ", simulated " + simulated);
        assertTrue(maxInnings >= 5, "the race crossed several innings boundaries: " + maxInnings);
        System.out.printf("SimulatorManualRace: %d balls (manual %d, simulated %d), innings up to %d, manual lost-race retries %d, simulator raceSkips %d%n",
                all.size(), manual, simulated, maxInnings, manualRaces.get(), status.raceSkips());
    }
}
