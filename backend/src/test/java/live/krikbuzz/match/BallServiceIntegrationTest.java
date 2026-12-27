package live.krikbuzz.match;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest
@ActiveProfiles("test")
class BallServiceIntegrationTest {
    @Autowired BallService service;
    @Autowired MatchRepository matches;

    private String newMatch(int overs) {
        String id = "t-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", overs));
        return id;
    }
    private static BallInput dot() { return new BallInput(null, "Bat", "Bowl", 0, null, null, null, null, null); }
    private static BallInput runs(int r) { return new BallInput(null, "Bat", "Bowl", r, null, null, null, null, null); }
    private static BallInput wide() { return new BallInput(null, "Bat", "Bowl", 0, ExtraType.WIDE, 1, null, null, null); }
    private static BallInput wicket() { return new BallInput(null, "Bat", "Bowl", 0, null, null, true, WicketKind.BOWLED, null); }

    @Test
    void seqIsGaplessAndOverBallNumberingFollowsLegalBallsOnly() {
        String m = newMatch(20);
        Ball w0 = service.record(m, wide());                    // wide before any legal ball
        assertEquals(1, w0.getSeq()); assertEquals(0, w0.getOverNo()); assertEquals(0, w0.getBallInOver()); assertFalse(w0.isLegal());
        for (int i = 1; i <= 3; i++) assertEquals(i, service.record(m, dot()).getBallInOver());
        Ball w1 = service.record(m, wide());                    // wide mid-over keeps ball count at 3
        assertEquals(3, w1.getBallInOver()); assertEquals(0, w1.getOverNo());
        for (int i = 4; i <= 6; i++) assertEquals(i, service.record(m, dot()).getBallInOver());
        Ball first = service.record(m, dot());                  // 7th legal ball starts over 1
        assertEquals(1, first.getOverNo()); assertEquals(1, first.getBallInOver());
        List<Ball> all = service.since(m, 0, 100);
        for (int i = 0; i < all.size(); i++) assertEquals(i + 1, all.get(i).getSeq());
    }

    @Test
    void scoreCountsBatRunsAndExtrasButOnlyLegalBallsForOvers() {
        String m = newMatch(20);
        service.record(m, runs(4));
        service.record(m, new BallInput(null, "Bat", "Bowl", 0, ExtraType.WIDE, 5, null, null, null));     // wide + 4 run => 5
        service.record(m, new BallInput(null, "Bat", "Bowl", 6, ExtraType.NO_BALL, 1, null, null, null));  // no-ball six => 7
        service.record(m, new BallInput(null, "Bat", "Bowl", 0, ExtraType.LEG_BYE, 2, null, null, null));  // legal, 2
        service.record(m, wicket());
        Score s = service.score(m).current();
        assertEquals(4 + 5 + 7 + 2, s.runs());
        assertEquals(3, s.legalBalls());       // four, leg bye, wicket ball
        assertEquals("0.3", s.overs());
        assertEquals(1, s.wickets());
        assertEquals(36.0, s.runRate());       // 18 runs in 3 balls
    }

    @Test
    void inningsEndsWhenOversAreBowled_andNewInningsMustBeExplicit() {
        String m = newMatch(1);
        for (int i = 0; i < 6; i++) service.record(m, runs(1));
        assertTrue(service.score(m).current().complete());
        assertThrows(InningsCompleteException.class, () -> service.record(m, dot()));
        assertThrows(InvalidBallException.class, () -> service.record(m, new BallInput(3, "B", "W", 0, null, null, null, null, null)));
        Ball first2 = service.record(m, new BallInput(2, "B", "W", 1, null, null, null, null, null));
        assertEquals(2, first2.getInnings()); assertEquals(0, first2.getOverNo()); assertEquals(1, first2.getBallInOver());
        assertEquals(7, first2.getSeq());      // seq continues across innings
        assertEquals(1, service.score(m).current().runs());
        assertThrows(InvalidBallException.class, () -> service.record(m, new BallInput(1, "B", "W", 0, null, null, null, null, null)));
    }

    @Test
    void cannotStartNextInningsWhileCurrentInProgress() {
        String m = newMatch(20);
        service.record(m, dot());
        assertThrows(InningsCompleteException.class, () -> service.record(m, new BallInput(2, "B", "W", 0, null, null, null, null, null)));
    }

    @Test
    void tenWicketsEndInningsEvenOnFirstOver() {
        String m = newMatch(20);
        for (int i = 0; i < 10; i++) service.record(m, wicket());
        Score s = service.score(m).current();
        assertTrue(s.complete()); assertEquals(10, s.wickets());
        assertThrows(InningsCompleteException.class, () -> service.record(m, dot()));
    }

    @Test
    void invalidBallIsRejectedAndConsumesNoSequenceNumber() {
        String m = newMatch(20);
        service.record(m, dot());
        assertThrows(InvalidBallException.class, () -> service.record(m, new BallInput(null, "B", "W", 3, ExtraType.WIDE, 1, null, null, null)));
        assertEquals(2, service.record(m, dot()).getSeq());
        assertEquals(2, service.score(m).lastSeq());
    }

    @Test
    void sinceReturnsOnlyNewerBallsInOrderAndHonoursLimit() {
        String m = newMatch(20);
        for (int i = 0; i < 8; i++) service.record(m, dot());
        assertEquals(List.of(6L, 7L, 8L), service.since(m, 5, 100).stream().map(Ball::getSeq).toList());
        assertEquals(List.of(1L, 2L, 3L), service.since(m, 0, 3).stream().map(Ball::getSeq).toList());
        assertTrue(service.since(m, 8, 100).isEmpty());
        assertTrue(service.since(m, 999, 100).isEmpty());
    }

    @Test
    void unknownMatchIs404() {
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.record("nope", dot())).getStatusCode().value());
        assertThrows(ResponseStatusException.class, () -> service.since("nope", 0, 10));
        assertThrows(ResponseStatusException.class, () -> service.score("nope"));
    }

    @Test
    void emptyMatchScoreIsZero() {
        Score s = service.score(newMatch(20)).current();
        assertEquals(0, s.runs()); assertEquals("0.0", s.overs()); assertEquals(0.0, s.runRate());
    }
}
