package live.krikbuzz.ws;

import java.util.List;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.BallView;
import org.springframework.stereotype.Component;

/** Reads through the existing M2 BallService (short read-only transactions), mapping to the M2 wire type. */
@Component
class DbBallFeedReader implements BallFeedReader {
    private final BallService ballService;

    DbBallFeedReader(BallService ballService) {
        this.ballService = ballService;
    }

    @Override
    public List<BallView> since(String matchId, long since, int limit) {
        return ballService.since(matchId, since, limit).stream().map(BallView::of).toList();
    }

    @Override
    public long lastSeq(String matchId) {
        return ballService.score(matchId).lastSeq();
    }
}
