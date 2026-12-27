package live.krikbuzz.match;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ScoreTest {
    private static Score s(long runs, long legal, long wkts, int limit) {
        return Score.of(new InningsTotals(1, runs, legal, wkts), limit);
    }

    @Test void noBallsBowledGivesZeroRunRateNotNaN() {
        Score x = s(0, 0, 0, 20);
        assertEquals("0.0", x.overs());
        assertEquals(0.0, x.runRate());
        assertFalse(x.complete());
    }

    @Test void extrasWithNoLegalBallsStillZeroRunRate() { // e.g. two wides at the start of the innings
        assertEquals(0.0, s(2, 0, 0, 20).runRate());
    }

    @Test void oversNotationRollsOverAtSix() {
        assertEquals("0.5", s(0, 5, 0, 20).overs());
        Score six = s(0, 6, 0, 20);
        assertEquals("1.0", six.overs());
        assertEquals(1, six.completedOvers());
        assertEquals(0, six.ballsInCurrentOver());
        Score seven = s(0, 7, 0, 20);
        assertEquals("1.1", seven.overs());
        assertEquals(1, seven.ballsInCurrentOver());
    }

    @Test void runRateIsRunsPerOverRoundedToTwoDecimals() {
        assertEquals(8.57, s(10, 7, 0, 20).runRate());   // 10 / (7/6)
        assertEquals(6.0, s(6, 6, 0, 20).runRate());
        assertEquals(12.0, s(2, 1, 0, 20).runRate());
        assertEquals(7.5, s(15, 12, 0, 20).runRate());
    }

    @Test void completeWhenAllOutOrOversBowled() {
        assertFalse(s(50, 30, 9, 20).complete());
        assertTrue(s(50, 30, 10, 20).complete());
        assertFalse(s(50, 119, 3, 20).complete());
        assertTrue(s(50, 120, 3, 20).complete());
        assertTrue(s(5, 6, 0, 1).complete());
    }
}
