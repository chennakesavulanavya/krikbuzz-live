package live.krikbuzz.match.simulator;

import java.util.Random;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.ExtraType;
import live.krikbuzz.match.WicketKind;

/**
 * Produces cricket-valid deliveries for the demo match. Pure and seedable; knows nothing about persistence. It only
 * emits combinations accepted by {@code BallRules.validate}; whether the innings can take another ball is decided by
 * {@code BallService.record}, which stays the single authority.
 *
 * <p>Player names are generic and derived from the stored innings state (wickets fallen, overs bowled), so they never
 * contradict it. No commentary is generated.
 */
public final class DeliveryGenerator {
    private static final int[] BAT_RUNS = {0, 1, 2, 3, 4, 6};
    // Weights per 1000 deliveries: dot, 1, 2, 3, 4, 6 | wicket | wide | no-ball | bye | leg-bye
    private static final int[] CUMULATIVE = cumulative(330, 300, 80, 10, 90, 40, 50, 40, 25, 20, 15);
    private static final WicketKind[] LEGAL_WICKETS = WicketKind.values();
    private static final WicketKind[] WIDE_WICKETS = {WicketKind.STUMPED, WicketKind.HIT_WICKET, WicketKind.RUN_OUT};

    private final Random random;

    public DeliveryGenerator(long seed) { this.random = new Random(seed); }

    private static int[] cumulative(int... w) {
        int[] c = new int[w.length];
        int sum = 0;
        for (int i = 0; i < w.length; i++) c[i] = (sum += w[i]);
        if (sum != 1000) throw new IllegalStateException("weights must sum to 1000");
        return c;
    }

    /**
     * @param wickets   wickets already fallen in the innings the delivery belongs to
     * @param legalBalls legal balls already bowled in that innings
     * @param innings   explicit innings number for the first ball of a new innings, otherwise null (current innings)
     */
    public BallInput next(long wickets, long legalBalls, Integer innings) {
        String batter = "Batter " + (Math.min(wickets, 10) + 1);
        String bowler = "Bowler " + ((legalBalls / 6) % 5 + 1);
        int r = random.nextInt(1000), k = 0;
        while (r >= CUMULATIVE[k]) k++;
        if (k < BAT_RUNS.length) return new BallInput(innings, batter, bowler, BAT_RUNS[k], null, null, null, null, null);
        return switch (k) {
            case 6 -> {
                WicketKind kind = LEGAL_WICKETS[random.nextInt(LEGAL_WICKETS.length)];
                int bat = kind == WicketKind.RUN_OUT ? random.nextInt(3) : 0;
                yield new BallInput(innings, batter, bowler, bat, null, null, true, kind, null);
            }
            case 7 -> {                                                    // wide: no bat runs; a run-out/stumping is rare
                int extra = random.nextInt(10) == 0 ? 5 : 1;
                if (random.nextInt(50) == 0) {
                    yield new BallInput(innings, batter, bowler, 0, ExtraType.WIDE, extra, true,
                            WIDE_WICKETS[random.nextInt(WIDE_WICKETS.length)], null);
                }
                yield new BallInput(innings, batter, bowler, 0, ExtraType.WIDE, extra, null, null, null);
            }
            case 8 -> {                                                    // no-ball: bat runs allowed; only a run-out is possible
                int[] bat = {0, 0, 1, 1, 2, 4, 6};
                if (random.nextInt(50) == 0) {
                    yield new BallInput(innings, batter, bowler, 0, ExtraType.NO_BALL, 1, true, WicketKind.RUN_OUT, null);
                }
                yield new BallInput(innings, batter, bowler, bat[random.nextInt(bat.length)], ExtraType.NO_BALL, 1, null, null, null);
            }
            default -> {                                                   // bye (9) / leg bye (10): legal, no bat runs
                int[] extra = {1, 1, 2, 4};
                yield new BallInput(innings, batter, bowler, 0, k == 9 ? ExtraType.BYE : ExtraType.LEG_BYE,
                        extra[random.nextInt(extra.length)], null, null, null);
            }
        };
    }
}
