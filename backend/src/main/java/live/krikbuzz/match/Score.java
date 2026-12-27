package live.krikbuzz.match;

/** Derived scoreboard for one innings. Pure function of the stored ball totals. */
public record Score(int innings, long runs, long wickets, long legalBalls, String overs, int completedOvers,
        int ballsInCurrentOver, double runRate, boolean complete) {

    public static final int WICKETS_IN_INNINGS = 10;

    public static Score of(InningsTotals t, int oversLimit) {
        long legal = t.legalBalls();
        double rr = legal == 0 ? 0.0 : Math.round(t.runs() * 6.0 / legal * 100.0) / 100.0;
        boolean done = t.wickets() >= WICKETS_IN_INNINGS || legal >= oversLimit * 6L;
        return new Score(t.innings(), t.runs(), t.wickets(), legal, (legal / 6) + "." + (legal % 6),
                (int) (legal / 6), (int) (legal % 6), rr, done);
    }
}
