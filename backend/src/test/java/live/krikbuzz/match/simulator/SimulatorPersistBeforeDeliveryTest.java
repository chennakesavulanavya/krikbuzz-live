package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.persistence.EntityManagerFactory;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Proves that a ball is delivered only after its transaction committed, on the real stack (database, dispatcher polling,
 * real WebSocket client), for both a direct BallService.record() and a simulator tick. A test transaction manager parks
 * the write commit; while it is parked the ball is invisible to every other reader and no client receives it.
 */
// Own context (own properties): close it after the class so its connection pool is released. Cached contexts each hold a Hikari
// pool; on PostgreSQL (max_connections 100) too many cached pools starve later test classes ("too many clients already").
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(SimulatorPersistBeforeDeliveryTest.Cfg.class)
class SimulatorPersistBeforeDeliveryTest {
    static final String SIM_MATCH = "pbd-" + UUID.randomUUID().toString().substring(0, 8);

    @TestConfiguration
    static class Cfg {
        @Bean @Primary
        CommitLatchTransactionManager transactionManager(EntityManagerFactory emf) { return new CommitLatchTransactionManager(emf); }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("krikbuzz.simulator.allowed-match-ids", () -> SIM_MATCH);
        r.add("krikbuzz.simulator.interval-ms", () -> "3000");
    }

    @LocalServerPort int port;
    @Autowired CommitLatchTransactionManager txm;
    @Autowired MatchRepository matches;
    @Autowired BallService service;
    @Autowired MatchSimulator simulator;

    private static BallInput dot() { return new BallInput(null, "Bat", "Bowl", 0, null, null, null, null, null); }

    private String newMatch(String id) {
        matches.save(new Match(id, "A", "B", 20));
        return id;
    }

    private void assertNothingVisibleFor(String match, SimWsClient client, long holdMs, Thread writer) throws Exception {
        long end = System.nanoTime() + holdMs * 1_000_000L;
        int polls = 0;
        while (System.nanoTime() < end) {
            assertTrue(writer.isAlive(), "the writer must still be parked in commit");
            assertEquals(0, client.ofType("ball").size(), "a client received a ball before its transaction committed");
            assertTrue(service.since(match, 0, 10).isEmpty(), "an uncommitted ball is visible to another transaction");
            assertEquals(0, service.score(match).lastSeq(), "uncommitted last_seq is visible");
            polls++;
            Thread.sleep(100);
        }
        assertTrue(polls >= 10);
    }

    @Test void aClientSeesNothingWhileTheCommitIsHeldAndTheBallOnlyAfterTheCommit_directRecord() throws Exception {
        String m = newMatch("pbd-d-" + UUID.randomUUID().toString().substring(0, 8));
        SimWsClient c = SimWsClient.connect(port, m, 0);
        CommitLatchTransactionManager.Hold hold = txm.arm(CommitLatchTransactionManager.Mode.HOLD_BEFORE_COMMIT);
        try {
            assertTrue(c.awaitType("live", 1, 5000));
            Thread writer = new Thread(() -> service.record(m, dot()), "pbd-writer");
            writer.start();
            assertTrue(hold.entered.await(10, TimeUnit.SECONDS), "the write transaction never reached commit");
            assertNothingVisibleFor(m, c, 1500, writer);                       // ~7 dispatcher polls of 200 ms
            long tRelease = System.nanoTime();
            hold.release.countDown();
            assertTrue(c.awaitType("ball", 1, 5000), "the ball must be delivered once committed");
            long arrival = c.ofType("ball").get(0).nanos();
            assertTrue(arrival > tRelease, "delivery must follow the release of the commit");
            assertEquals(1, SimWsClient.json(c.ofType("ball").get(0).text()).get("ball").get("seq").asLong());
            writer.join(5000);
            assertEquals(1, service.since(m, 0, 10).size());
        } finally { hold.release.countDown(); c.close(); }
    }

    @Test void aSimulatorTickHasTheSameGuarantee() throws Exception {
        String m = newMatch(SIM_MATCH);
        SimWsClient c = SimWsClient.connect(port, m, 0);
        CommitLatchTransactionManager.Hold hold = txm.arm(CommitLatchTransactionManager.Mode.HOLD_BEFORE_COMMIT);
        try {
            assertTrue(c.awaitType("live", 1, 5000));
            simulator.start(m);                                                 // first tick runs immediately on a simulator thread
            assertTrue(hold.entered.await(10, TimeUnit.SECONDS), "the simulator's transaction never reached commit");
            AtomicReference<Thread> tick = new AtomicReference<>();
            for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith("match-simulator-") && t.isAlive()) tick.set(t);
            assertNotNull(tick.get(), "the simulator thread");
            assertNothingVisibleFor(m, c, 1500, tick.get());
            assertEquals(0, simulator.status(m).ballsGenerated(), "the simulator has not counted an uncommitted ball");
            long tRelease = System.nanoTime();
            hold.release.countDown();
            assertTrue(c.awaitType("ball", 1, 5000));
            assertTrue(c.ofType("ball").get(0).nanos() > tRelease);
            assertEquals(1, SimWsClient.json(c.ofType("ball").get(0).text()).get("ball").get("seq").asLong());
        } finally { hold.release.countDown(); simulator.stop(m); c.close(); }
    }

    @Test void negativeControl_ifTheCommitHappensFirstTheClientDoesReceiveTheBallWhileTheThreadIsStillParked() throws Exception {
        String m = newMatch("pbd-c-" + UUID.randomUUID().toString().substring(0, 8));
        SimWsClient c = SimWsClient.connect(port, m, 0);
        CommitLatchTransactionManager.Hold hold = txm.arm(CommitLatchTransactionManager.Mode.COMMIT_THEN_HOLD);
        try {
            assertTrue(c.awaitType("live", 1, 5000));
            Thread writer = new Thread(() -> service.record(m, dot()), "pbd-control-writer");
            writer.start();
            assertTrue(hold.entered.await(10, TimeUnit.SECONDS));
            assertTrue(writer.isAlive(), "still parked after the commit");
            assertTrue(c.awaitType("ball", 1, 5000), "this observation method must detect a committed ball: otherwise the main test proves nothing");
            assertFalse(service.since(m, 0, 10).isEmpty());
            hold.release.countDown();
            writer.join(5000);
        } finally { hold.release.countDown(); c.close(); }
    }
}
