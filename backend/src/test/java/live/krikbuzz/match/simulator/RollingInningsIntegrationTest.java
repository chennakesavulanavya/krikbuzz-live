package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import live.krikbuzz.match.Ball;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.InningsCompleteException;
import live.krikbuzz.match.InvalidBallException;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import live.krikbuzz.match.Score;
import live.krikbuzz.match.WicketKind;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * R1–R7: rolling innings through the real BallService (no change to BallService; innings 3, 4, ... are an existing
 * behaviour that this class pins down), plus the real REST and WebSocket paths across innings boundaries.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RollingInningsIntegrationTest {
    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService service;
    @Autowired JdbcTemplate jdbc;
    final ObjectMapper om = new ObjectMapper();

    private String newMatch(int overs) {
        String id = "r-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", overs));
        return id;
    }
    private static BallInput ball(Integer innings, int runs) { return new BallInput(innings, "Bat", "Bowl", runs, null, null, null, null, null); }
    private static BallInput wicket(Integer innings) { return new BallInput(innings, "Bat", "Bowl", 0, null, null, true, WicketKind.BOWLED, null); }

    /** Records one complete 1-over innings (6 legal balls) and returns the last ball. */
    private Ball innings(String m, int number, int runsPerBall) {
        Ball last = null;
        for (int i = 0; i < 6; i++) last = service.record(m, ball(i == 0 && number > 1 ? Integer.valueOf(number) : null, runsPerBall));
        return last;
    }

    @Test void r1_innings3StartsAfterInnings2WithoutResettingAnything() {
        String m = newMatch(1);
        innings(m, 1, 1);
        innings(m, 2, 2);
        assertTrue(service.score(m).current().complete());
        assertEquals(2, service.score(m).current().innings());
        assertEquals(12, service.score(m).lastSeq());

        Ball first3 = service.record(m, ball(3, 4));
        assertEquals(3, first3.getInnings());
        assertEquals(13, first3.getSeq(), "sequence continues, never resets");
        assertEquals(0, first3.getOverNo());
        assertEquals(1, first3.getBallInOver());
        assertTrue(first3.isLegal());

        BallService.ScoreView v = service.score(m);
        assertEquals(3, v.current().innings(), "/score shows only the latest innings");
        assertEquals(4, v.current().runs(), "totals are scoped to innings 3");
        assertEquals(1, v.current().legalBalls());
        assertEquals("0.1", v.current().overs());
        assertFalse(v.current().complete());
        assertEquals(13, v.lastSeq());
    }

    @Test void r2_inningsProgressionRulesHoldForInnings2To4() {
        String m = newMatch(1);
        innings(m, 1, 0);
        service.record(m, ball(2, 0));                                           // innings 2 in progress
        assertThrows(InningsCompleteException.class, () -> service.record(m, ball(3, 0)), "3 while 2 is in progress");
        for (int i = 0; i < 5; i++) service.record(m, ball(null, 0));            // complete innings 2
        assertThrows(InningsCompleteException.class, () -> service.record(m, ball(null, 0)), "null after completion");
        assertThrows(InningsCompleteException.class, () -> service.record(m, ball(2, 0)), "re-entering a complete innings");
        assertThrows(InvalidBallException.class, () -> service.record(m, ball(4, 0)), "skipping innings 3");
        service.record(m, ball(3, 0));                                           // the legal next innings
        assertThrows(InvalidBallException.class, () -> service.record(m, ball(2, 0)), "going back to innings 2");
        assertThrows(InvalidBallException.class, () -> service.record(m, ball(1, 0)), "going back to innings 1");
        assertThrows(InningsCompleteException.class, () -> service.record(m, ball(4, 0)), "4 while 3 is in progress");
        assertEquals(13, service.score(m).lastSeq(), "rejected balls consumed no sequence number");
    }

    @Test void r3_twentyFiveConsecutiveInningsKeepSequenceGaplessAndTotalsScopedToEachInnings() {
        String m = newMatch(1);
        for (int i = 1; i <= 25; i++) {
            for (int b = 0; b < 6; b++) service.record(m, ball(b == 0 && i > 1 ? i : null, i % 7));
        }
        List<Ball> all = service.since(m, 0, 1000);
        assertEquals(150, all.size());
        for (int k = 0; k < all.size(); k++) {
            Ball b = all.get(k);
            assertEquals(k + 1, b.getSeq(), "gapless");
            assertEquals(k / 6 + 1, b.getInnings());
            assertEquals(0, b.getOverNo());
            assertEquals(k % 6 + 1, b.getBallInOver());
        }
        BallService.ScoreView v = service.score(m);
        assertEquals(25, v.current().innings());
        assertEquals(6 * (25 % 7), v.current().runs(), "only innings 25 is counted");
        assertEquals(6, v.current().legalBalls());
        assertTrue(v.current().complete());
        assertEquals(150, v.lastSeq());
    }

    @Test void r4_tenWicketsCompleteInnings3AndTheNextInningsStartsAfterIt() {
        String m = newMatch(20);
        for (int i = 0; i < 10; i++) service.record(m, wicket(null));       // innings 1
        for (int i = 0; i < 10; i++) service.record(m, wicket(i == 0 ? 2 : null));          // innings 2
        for (int i = 0; i < 9; i++) service.record(m, wicket(i == 0 ? 3 : null));           // innings 3: nine down
        service.record(m, ball(null, 1));
        assertFalse(service.score(m).current().complete());
        service.record(m, wicket(null));                                                    // tenth wicket
        Score s = service.score(m).current();
        assertEquals(3, s.innings());
        assertEquals(10, s.wickets());
        assertTrue(s.complete());
        assertEquals(11, s.legalBalls());
        assertThrows(InningsCompleteException.class, () -> service.record(m, ball(null, 0)));
        Ball first4 = service.record(m, ball(4, 0));
        assertEquals(4, first4.getInnings());
        assertEquals(32, first4.getSeq());
        assertEquals(0, service.score(m).current().wickets(), "wickets are per innings");
    }

    @Test void r5_restAndWebSocketAreCoherentAcrossInningsBoundaries() throws Exception {
        String m = newMatch(1);
        innings(m, 1, 1); innings(m, 2, 1); innings(m, 3, 1);                   // seq 1..18
        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/matches/" + m + "/balls?since=8")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        JsonNode rest = om.readTree(r.body()).get("balls");
        assertEquals(10, rest.size());
        for (int i = 0; i < rest.size(); i++) {
            long seq = 9 + i;
            assertEquals(seq, rest.get(i).get("seq").asLong());
            assertEquals((seq - 1) / 6 + 1, rest.get(i).get("innings").asLong());
        }
        JsonNode score = om.readTree(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/matches/" + m + "/score")).build(),
                HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(3, score.get("current").get("innings").asInt(), "/score is the latest innings only");
        assertEquals(18, score.get("lastSeq").asLong());

        SimWsClient c = SimWsClient.connect(port, m, 8);
        try {
            assertTrue(c.awaitType("live", 1, 5000), "live frame after the replay");
            service.record(m, ball(4, 1));                                        // innings 4 while connected
            assertTrue(c.awaitType("ball", 11, 5000), "ten replayed balls plus the live one");
            List<JsonNode> balls = new ArrayList<>();
            for (SimWsClient.Msg msg : c.ofType("ball")) balls.add(SimWsClient.json(msg.text()).get("ball"));
            for (int i = 0; i < balls.size(); i++) {
                long seq = 9 + i;
                assertEquals(seq, balls.get(i).get("seq").asLong(), "in order, exactly once");
                assertEquals((seq - 1) / 6 + 1, balls.get(i).get("innings").asLong());
            }
            assertEquals(4, balls.get(10).get("innings").asInt());
            assertEquals(19, balls.get(10).get("seq").asLong());
        } finally { c.close(); }
    }

    @Test void r6_concurrentWritersAcrossInningsBoundariesKeepTheSequenceGaplessAndNeverOverfillAnInnings() throws Exception {
        String m = newMatch(1);
        int threads = 4, iterations = 150;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger races = new AtomicInteger(), ok = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < iterations; i++) {
                    Score cur = service.score(m).current();
                    try {
                        service.record(m, ball(cur.complete() ? cur.innings() + 1 : null, 1));
                        ok.incrementAndGet();
                    } catch (InningsCompleteException | InvalidBallException expected) {
                        races.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
        pool.shutdownNow();
        List<Ball> all = service.since(m, 0, 1000);
        assertEquals(ok.get(), all.size());
        assertEquals(all.size(), service.score(m).lastSeq());
        int[] legalPerInnings = new int[all.get(all.size() - 1).getInnings() + 2];
        int prevInnings = 1;
        for (int k = 0; k < all.size(); k++) {
            assertEquals(k + 1, all.get(k).getSeq(), "gapless, no duplicates");
            assertTrue(all.get(k).getInnings() >= prevInnings, "innings never go backwards");
            prevInnings = all.get(k).getInnings();
            legalPerInnings[prevInnings]++;
        }
        for (int i = 1; i <= prevInnings; i++) assertTrue(legalPerInnings[i] <= 6, "innings " + i + " holds " + legalPerInnings[i] + " legal balls");
        for (int i = 1; i < prevInnings; i++) assertEquals(6, legalPerInnings[i], "every finished innings is exactly one over");
        assertTrue(prevInnings >= 10, "the stress really crossed innings boundaries: " + prevInnings + " (races " + races + ")");
    }

    @Test void r7_scoreAndRecordStayFastOnAMatchWithThirtySixThousandBallsInThreeHundredInnings() {
        String big = newMatch(20);
        List<Object[]> rows = new ArrayList<>();
        long seq = 0;
        for (int inn = 1; inn <= 300; inn++) {
            for (int k = 0; k < 120; k++) {
                rows.add(new Object[] {big, ++seq, inn, k / 6, k % 6 + 1, true, "Batter 1", "Bowler 1", 1, 0, false});
            }
        }
        jdbc.batchUpdate("insert into balls (match_id, seq, innings, over_no, ball_in_over, legal, batter, bowler, runs_bat, extra_runs, wicket) "
                + "values (?,?,?,?,?,?,?,?,?,?,?)", rows);
        jdbc.update("update matches set last_seq = ? where id = ?", seq, big);

        String small = newMatch(20);
        service.record(small, ball(null, 1));
        long bigMedian = medianNanos(() -> service.score(big)), smallMedian = medianNanos(() -> service.score(small));
        long t0 = System.nanoTime();
        Ball next = service.record(big, ball(301, 1));
        long recordMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("R7 scale: score() median big=%.2f ms small=%.2f ms; record() on the big match %d ms%n",
                bigMedian / 1e6, smallMedian / 1e6, recordMs);
        assertEquals(36_001, next.getSeq());
        assertEquals(301, next.getInnings());
        assertEquals(301, service.score(big).current().innings());
        assertEquals(1, service.score(big).current().legalBalls(), "per-innings aggregates, not per-match");
        assertTrue(bigMedian < 250_000_000L, "score() on a 36,000-ball match took " + bigMedian / 1e6 + " ms (median)");
        assertTrue(recordMs < 1000, "record() took " + recordMs + " ms");
    }

    private static long medianNanos(Runnable r) {
        r.run();                                                                  // warm-up
        long[] t = new long[21];
        for (int i = 0; i < t.length; i++) { long s = System.nanoTime(); r.run(); t[i] = System.nanoTime() - s; }
        java.util.Arrays.sort(t);
        return t[t.length / 2];
    }
}
