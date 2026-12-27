package live.krikbuzz.match;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class BallRulesTest {
    private static BallInput in(Integer bat, ExtraType x, Integer extra, Boolean w, WicketKind k) {
        return new BallInput(null, "Kohli", "Bumrah", bat, x, extra, w, k, null);
    }
    private static void bad(BallInput i) { assertThrows(InvalidBallException.class, () -> BallRules.validate(i)); }
    private static void ok(BallInput i) { assertDoesNotThrow(() -> BallRules.validate(i)); }

    @Test void legalityOfDeliveries() {
        assertTrue(BallRules.isLegal(in(1, null, null, null, null)));
        assertFalse(BallRules.isLegal(in(0, ExtraType.WIDE, 1, null, null)));
        assertFalse(BallRules.isLegal(in(0, ExtraType.NO_BALL, 1, null, null)));
        assertTrue(BallRules.isLegal(in(0, ExtraType.BYE, 2, null, null)));
        assertTrue(BallRules.isLegal(in(0, ExtraType.LEG_BYE, 1, null, null)));
    }

    @Test void plainDeliveriesAreValid() {
        ok(in(0, null, null, null, null));
        ok(in(6, null, null, null, null));
        ok(in(null, null, null, null, null)); // omitted runs == dot ball
    }

    @Test void extrasNeedATypeAndTypesNeedAtLeastOneRun() {
        bad(in(0, null, 1, null, null));
        bad(in(0, ExtraType.WIDE, 0, null, null));
        bad(in(0, ExtraType.NO_BALL, null, null, null));
        bad(in(0, ExtraType.BYE, 0, null, null));
    }

    @Test void noBatRunsOffWideByeLegBye_butAllowedOffNoBall() {
        bad(in(2, ExtraType.WIDE, 1, null, null));
        bad(in(1, ExtraType.BYE, 1, null, null));
        bad(in(1, ExtraType.LEG_BYE, 1, null, null));
        ok(in(4, ExtraType.NO_BALL, 1, null, null));
    }

    @Test void wicketNeedsKindAndKindNeedsWicket() {
        bad(in(0, null, null, true, null));
        bad(in(0, null, null, false, WicketKind.BOWLED));
        ok(in(0, null, null, true, WicketKind.BOWLED));
    }

    @Test void dismissalsPossibleOnNoBallAndWideAreRestricted() {
        ok(in(0, ExtraType.NO_BALL, 1, true, WicketKind.RUN_OUT));
        bad(in(0, ExtraType.NO_BALL, 1, true, WicketKind.CAUGHT));
        bad(in(0, ExtraType.NO_BALL, 1, true, WicketKind.BOWLED));
        ok(in(0, ExtraType.WIDE, 1, true, WicketKind.STUMPED));
        ok(in(0, ExtraType.WIDE, 1, true, WicketKind.RUN_OUT));
        bad(in(0, ExtraType.WIDE, 1, true, WicketKind.LBW));
        bad(in(0, ExtraType.WIDE, 1, true, WicketKind.CAUGHT));
    }
}
