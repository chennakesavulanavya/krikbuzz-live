package live.krikbuzz.match;

/** Wire format of a delivery (REST and, later, WebSocket). */
public record BallView(long seq, int innings, int over, int ballInOver, boolean legal, String batter, String bowler,
        int runsBat, ExtraType extraType, int extraRuns, int totalRuns, boolean wicket, WicketKind wicketKind,
        String commentary) {
    public static BallView of(Ball b) {
        return new BallView(b.getSeq(), b.getInnings(), b.getOverNo(), b.getBallInOver(), b.isLegal(), b.getBatter(),
                b.getBowler(), b.getRunsBat(), b.getExtraType(), b.getExtraRuns(), b.totalRuns(), b.isWicket(),
                b.getWicketKind(), b.getCommentary());
    }
}
