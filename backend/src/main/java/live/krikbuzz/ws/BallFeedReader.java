package live.krikbuzz.ws;

import java.util.List;
import live.krikbuzz.match.BallView;

/** Read-only view of committed balls. The dispatcher and every replay read through this seam. */
public interface BallFeedReader {
    /** Committed balls with seq greater than {@code since}, ascending, at most {@code limit}. */
    List<BallView> since(String matchId, long since, int limit);

    /** Highest committed sequence number of the match (0 if none). */
    long lastSeq(String matchId);
}
