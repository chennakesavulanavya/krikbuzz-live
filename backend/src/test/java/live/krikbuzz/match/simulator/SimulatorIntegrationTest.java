package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import live.krikbuzz.match.Ball;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The real stack at the default 2,000 ms interval: real scheduler, real database, real dispatcher, real WebSocket client.
 * Takes about a minute because it measures real time between deliveries.
 */
// Own context (own properties): close it after the class so its connection pool is released. Cached contexts each hold a Hikari
// pool; on PostgreSQL (max_connections 100) too many cached pools starve later test classes ("too many clients already").
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SimulatorIntegrationTest {
    static final String MATCH = "si-" + UUID.randomUUID().toString().substring(0, 8);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("krikbuzz.simulator.allowed-match-ids", () -> MATCH);
        // interval-ms deliberately not overridden: the default 2,000 ms is what is being verified
    }

    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService service;
    @Autowired MatchSimulator simulator;

    @Test void aBallAtLeastEveryThreeSecondsAcrossRollingInningsWithNoDuplicateJobs() throws Exception {
        matches.save(new Match(MATCH, "A", "B", 1));                           // one-over innings so that rollover happens quickly
        SimWsClient c = SimWsClient.connect(port, MATCH, 0);
        try {
            assertTrue(c.awaitType("live", 1, 5000));

            // many start requests, some concurrent: exactly one job
            SimulationStatus first = simulator.start(MATCH);
            ExecutorService pool = Executors.newFixedThreadPool(8);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<SimulationStatus>> starts = new ArrayList<>();
            for (int i = 0; i < 16; i++) starts.add(pool.submit(() -> { go.await(); return simulator.start(MATCH); }));
            go.countDown();
            for (Future<SimulationStatus> f : starts) assertEquals(first.startedAt(), f.get(10, TimeUnit.SECONDS).startedAt(), "one job");
            pool.shutdownNow();

            long t0 = System.nanoTime();
            assertTrue(SimWsClient.await(() -> c.ofType("ball").size() >= 30
                    && lastInnings(c) >= 3, 150_000), "30 balls including innings 3 were not delivered in time: " + c.ofType("ball").size());
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            SimulationStatus running = simulator.status(MATCH);
            assertTrue(running.running());
            assertNull(running.stoppedReason());
            simulator.stop(MATCH);

            List<SimWsClient.Msg> balls = c.ofType("ball");
            int n = balls.size();
            // increasing, gapless sequence; rolling innings; each ball committed before it was delivered
            long prevSeq = 0; int prevInnings = 1; long prevInningsLegal = 0;
            int maxInnings = 1;
            for (SimWsClient.Msg m : balls) {
                JsonNode b = SimWsClient.json(m.text()).get("ball");
                assertEquals(prevSeq + 1, b.get("seq").asLong(), "strictly consecutive sequence numbers");
                int innings = b.get("innings").asInt();
                assertTrue(innings == prevInnings || innings == prevInnings + 1, "innings only ever advance by one: " + prevInnings + " -> " + innings);
                if (innings != prevInnings) {
                    assertEquals(0, b.get("over").asInt(), "a new innings starts at over 0");
                    assertEquals(prevInningsLegal, 6, "the previous innings was a complete over (6 legal balls) or ended by wickets");
                    prevInningsLegal = 0;
                }
                if (b.get("legal").asBoolean()) prevInningsLegal++;
                prevInnings = innings; maxInnings = Math.max(maxInnings, innings);
                prevSeq = b.get("seq").asLong();
            }
            assertTrue(maxInnings >= 3, "rolled into innings 3, max innings " + maxInnings);

            long maxGapMs = 0, minGapMs = Long.MAX_VALUE;
            for (int i = 1; i < n; i++) {
                long gap = (balls.get(i).nanos() - balls.get(i - 1).nanos()) / 1_000_000L;
                maxGapMs = Math.max(maxGapMs, gap); minGapMs = Math.min(minGapMs, gap);
            }
            System.out.printf("SimulatorIntegration: %d balls in %d ms, innings up to %d, gap between consecutive deliveries min=%d ms max=%d ms%n",
                    n, elapsedMs, maxInnings, minGapMs, maxGapMs);
            assertTrue(maxGapMs <= 3000, "at least one ball every 3 s: largest gap was " + maxGapMs + " ms");
            assertTrue(minGapMs >= 1400, "no back-to-back deliveries and no second job: smallest gap was " + minGapMs + " ms");

            // the database agrees with what clients saw, and a single job produced everything
            List<Ball> stored = service.since(MATCH, 0, 1000);
            long lastSeq = service.score(MATCH).lastSeq();
            assertEquals(lastSeq, stored.size());
            assertEquals(simulator.status(MATCH).ballsGenerated(), lastSeq, "ballsGenerated equals the stored balls: no duplicate producer");
            for (int i = 0; i < stored.size(); i++) assertEquals(i + 1, stored.get(i).getSeq());

            // stopping really stops
            Thread.sleep(3000);
            assertEquals(lastSeq, service.score(MATCH).lastSeq(), "no ball after stop");
        } finally { simulator.stop(MATCH); c.close(); }
    }

    private static int lastInnings(SimWsClient c) {
        List<SimWsClient.Msg> b = c.ofType("ball");
        return b.isEmpty() ? 1 : SimWsClient.json(b.get(b.size() - 1).text()).get("ball").get("innings").asInt();
    }
}
