package live.krikbuzz.match;

/** Raw per-innings aggregates computed by the database. */
public record InningsTotals(int innings, long runs, long legalBalls, long wickets) {
    public static InningsTotals empty(int innings) { return new InningsTotals(innings, 0, 0, 0); }
}
