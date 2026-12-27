package live.krikbuzz.match;

/** Pure validation of a delivery against cricket rules. */
public final class BallRules {
    private BallRules() {}

    public static boolean isLegal(BallInput in) {
        return in.extraType() == null || in.extraType().isLegalDelivery();
    }

    public static void validate(BallInput in) {
        ExtraType x = in.extraType();
        int bat = in.runsBatOrZero(), extra = in.extraRunsOrZero();
        if (x == null && extra != 0) throw new InvalidBallException("extraRuns requires an extraType");
        if (x != null && extra < 1) throw new InvalidBallException(x + " must carry at least 1 extra run");
        if ((x == ExtraType.WIDE || x == ExtraType.BYE || x == ExtraType.LEG_BYE) && bat != 0) {
            throw new InvalidBallException(x + " cannot have runs off the bat");
        }
        boolean w = in.wicketOrFalse();
        if (w && in.wicketKind() == null) throw new InvalidBallException("wicketKind is required when wicket is true");
        if (!w && in.wicketKind() != null) throw new InvalidBallException("wicketKind given but wicket is false");
        if (w && x == ExtraType.NO_BALL && in.wicketKind() != WicketKind.RUN_OUT) {
            throw new InvalidBallException("Only a run out is possible on a no-ball");
        }
        if (w && x == ExtraType.WIDE && in.wicketKind() != WicketKind.RUN_OUT
                && in.wicketKind() != WicketKind.STUMPED && in.wicketKind() != WicketKind.HIT_WICKET) {
            throw new InvalidBallException("Only run out, stumped or hit wicket are possible on a wide");
        }
    }
}
