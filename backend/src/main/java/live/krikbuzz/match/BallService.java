package live.krikbuzz.match;

import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BallService {
    private final MatchRepository matches;
    private final BallRepository balls;

    public BallService(MatchRepository matches, BallRepository balls) {
        this.matches = matches;
        this.balls = balls;
    }

    /**
     * Persists one delivery. The match row is locked (SELECT ... FOR UPDATE) for the duration of the transaction,
     * so concurrent callers queue up: each reads consistent innings totals and receives the next gapless seq.
     */
    @Transactional
    public Ball record(String matchId, BallInput in) {
        Match m = matches.lockById(matchId).orElseThrow(() -> notFound(matchId));
        BallRules.validate(in);

        int latest = balls.latestInnings(matchId).orElse(1);
        int target = in.innings() == null ? latest : in.innings();
        if (target < latest) throw new InvalidBallException("Innings " + target + " is already over; current innings is " + latest);
        if (target > latest + 1) throw new InvalidBallException("Cannot skip to innings " + target);
        if (target == latest + 1 && !Score.of(totalsOf(matchId, latest), m.getOversLimit()).complete()) {
            throw new InningsCompleteException("Innings " + latest + " is still in progress");
        }
        Score before = Score.of(totalsOf(matchId, target), m.getOversLimit());
        if (before.complete()) throw new InningsCompleteException("Innings " + target + " is complete");

        boolean legal = BallRules.isLegal(in);
        int overNo = (int) (before.legalBalls() / 6);
        int ballInOver = before.ballsInCurrentOver() + (legal ? 1 : 0);
        Ball b = balls.save(new Ball(matchId, m.nextSeq(), target, overNo, ballInOver, legal, in));
        matches.save(m);
        return b;
    }

    @Transactional(readOnly = true)
    public List<Ball> since(String matchId, long since, int limit) {
        if (!matches.existsById(matchId)) throw notFound(matchId);
        return balls.findByMatchIdAndSeqGreaterThanOrderBySeqAsc(matchId, since, PageRequest.of(0, limit));
    }

    @Transactional(readOnly = true)
    public ScoreView score(String matchId) {
        Match m = matches.findById(matchId).orElseThrow(() -> notFound(matchId));
        int innings = balls.latestInnings(matchId).orElse(1);
        return new ScoreView(m.getId(), m.getTeamA(), m.getTeamB(), m.getOversLimit(), m.getStatus(), m.getLastSeq(),
                Score.of(totalsOf(matchId, innings), m.getOversLimit()));
    }

    private InningsTotals totalsOf(String matchId, int innings) {
        return balls.totals(matchId, innings).stream().findFirst().orElse(InningsTotals.empty(innings));
    }

    private static ResponseStatusException notFound(String id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Match not found: " + id);
    }

    public record ScoreView(String matchId, String teamA, String teamB, int oversLimit, MatchStatus status,
            long lastSeq, Score current) {}
}
