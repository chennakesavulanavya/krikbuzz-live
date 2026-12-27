package live.krikbuzz.match;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** Many simultaneous transactions against the same match(es); each record() runs in its own DB transaction. */
@SpringBootTest
@ActiveProfiles("test")
class ConcurrentSequenceTest {
    @Autowired BallService service;
    @Autowired MatchRepository matches;

    @Test
    void simultaneousTransactionsGetUniqueGaplessSequencesAndConsistentOverNumbering() throws Exception {
        String a = "c-" + UUID.randomUUID().toString().substring(0, 8);
        String b = "c-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(a, "A", "B", 20));
        matches.save(new Match(b, "A", "B", 20));
        int perMatch = 48, threads = 24;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads * 2), go = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();
        for (int i = 0; i < perMatch * 2; i++) {
            String match = i % 2 == 0 ? a : b;
            boolean wide = i % 7 == 0;   // mix legal and illegal deliveries
            BallInput in = wide
                    ? new BallInput(null, "Bat", "Bowl", 0, ExtraType.WIDE, 1, null, null, null)
                    : new BallInput(null, "Bat", "Bowl", 1, null, null, null, null, null);
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();                         // release all threads at once
                return service.record(match, in).getSeq();
            }));
        }
        go.countDown();
        List<Long> returned = new ArrayList<>();
        for (Future<Long> f : futures) returned.add(f.get(60, TimeUnit.SECONDS));
        pool.shutdown();

        for (String m : List.of(a, b)) {
            List<Ball> balls = service.since(m, 0, 1000);
            assertEquals(perMatch, balls.size());
            // gapless 1..N, strictly increasing
            assertEquals(IntStream.rangeClosed(1, perMatch).mapToObj(Long::valueOf).toList(),
                    balls.stream().map(Ball::getSeq).toList());
            assertEquals(perMatch, service.score(m).lastSeq());
            // replaying in seq order must reproduce the stored over/ball numbering => reads were serialised
            int legalSoFar = 0;
            for (Ball x : balls) {
                if (x.isLegal()) legalSoFar++;
                assertEquals(legalSoFar / 6 - (x.isLegal() && legalSoFar % 6 == 0 ? 1 : 0), x.getOverNo(), "over for seq " + x.getSeq());
                assertEquals(x.isLegal() ? ((legalSoFar - 1) % 6) + 1 : legalSoFar % 6, x.getBallInOver(), "ball for seq " + x.getSeq());
            }
        }
        // every caller received a distinct seq within its match (no duplicates handed out)
        Map<Long, Long> counts = returned.stream().collect(Collectors.groupingBy(s -> s, Collectors.counting()));
        counts.values().forEach(c -> assertEquals(2L, c));     // each seq issued exactly once per match (2 matches)
        assertEquals(perMatch, counts.size());
    }
}
