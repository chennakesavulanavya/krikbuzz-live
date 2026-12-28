package live.krikbuzz.match;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Test double for {@link BallService} (no database). Lives in this package because {@link Ball}'s constructor is
 * package-private. Behaviour is scripted through {@link #scoreFn} and {@link #recordFn}.
 */
public class StubBallService extends BallService {
    public volatile Function<String, ScoreView> scoreFn;
    public volatile BiFunction<String, BallInput, Ball> recordFn;
    public final List<BallInput> recorded = Collections.synchronizedList(new ArrayList<>());
    public final List<String> recordedMatches = Collections.synchronizedList(new ArrayList<>());

    public StubBallService() { super(null, null); }

    @Override public ScoreView score(String matchId) { return scoreFn.apply(matchId); }

    @Override public Ball record(String matchId, BallInput in) {
        recorded.add(in);
        recordedMatches.add(matchId);
        return recordFn.apply(matchId, in);
    }

    public static ScoreView view(String matchId, int innings, long wickets, long legalBalls, int oversLimit, long lastSeq) {
        Score s = Score.of(new InningsTotals(innings, 0, legalBalls, wickets), oversLimit);
        return new ScoreView(matchId, "A", "B", oversLimit, MatchStatus.LIVE, lastSeq, s);
    }

    public static Ball ball(String matchId, long seq, int innings, BallInput in) {
        return new Ball(matchId, seq, innings, 0, 1, true, in);
    }
}
