package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallRules;
import live.krikbuzz.match.ExtraType;
import live.krikbuzz.match.WicketKind;
import org.junit.jupiter.api.Test;

class DeliveryGeneratorTest {
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @Test void oneHundredThousandSeededDeliveriesAreAllValidUnderTheCricketRulesAndTheBeanConstraints() {
        DeliveryGenerator g = new DeliveryGenerator(20261227L);
        Map<ExtraType, Integer> extras = new EnumMap<>(ExtraType.class);
        Set<WicketKind> kinds = new HashSet<>();
        int wickets = 0, sixes = 0, dots = 0;
        for (int i = 0; i < 100_000; i++) {
            BallInput in = g.next(i % 10, i % 120, (i % 7 == 0) ? Integer.valueOf(2 + i % 5) : null);
            BallRules.validate(in);                                         // throws InvalidBallException if invalid
            assertTrue(VALIDATOR.validate(in).isEmpty(), "bean constraints violated by " + in);
            assertNull(in.commentary(), "the simulator writes no commentary");
            if (in.extraType() != null) extras.merge(in.extraType(), 1, Integer::sum);
            if (Boolean.TRUE.equals(in.wicket())) { wickets++; kinds.add(in.wicketKind()); }
            if (in.runsBat() != null && in.runsBat() == 6) sixes++;
            if (in.runsBat() != null && in.runsBat() == 0 && in.extraType() == null && !Boolean.TRUE.equals(in.wicket())) dots++;
        }
        for (ExtraType t : ExtraType.values()) assertTrue(extras.getOrDefault(t, 0) > 100, t + " should occur: " + extras);
        assertEquals(Set.of(WicketKind.values()), kinds, "every dismissal kind occurs");
        assertTrue(wickets > 3000 && wickets < 8000, "wicket rate " + wickets);
        assertTrue(sixes > 2000, "sixes " + sixes);
        assertTrue(dots > 20_000, "dots " + dots);
    }

    @Test void theSameSeedGivesTheSameSequenceAndDifferentSeedsDiffer() {
        DeliveryGenerator a = new DeliveryGenerator(1), b = new DeliveryGenerator(1), c = new DeliveryGenerator(2);
        boolean differs = false;
        for (int i = 0; i < 200; i++) {
            BallInput x = a.next(0, i, null), y = b.next(0, i, null), z = c.next(0, i, null);
            assertEquals(x, y);
            differs |= !x.equals(z);
        }
        assertTrue(differs);
    }

    @Test void namesAreGenericAndDerivedFromTheStoredInningsState() {
        DeliveryGenerator g = new DeliveryGenerator(5);
        for (int wickets = 0; wickets <= 9; wickets++) {
            BallInput in = g.next(wickets, 0, null);
            assertEquals("Batter " + (wickets + 1), in.batter());
            assertEquals("Bowler 1", in.bowler());
        }
        assertEquals("Bowler 1", g.next(0, 5, null).bowler());
        assertEquals("Bowler 2", g.next(0, 6, null).bowler());
        assertEquals("Bowler 5", g.next(0, 29, null).bowler());
        assertEquals("Bowler 1", g.next(0, 30, null).bowler(), "five bowlers rotate");
        assertEquals("Batter 11", g.next(99, 0, null).batter(), "bounded even for nonsense state");
        assertEquals(3, g.next(0, 0, 3).innings(), "the explicit innings is passed through");
        assertNull(g.next(0, 0, null).innings());
    }
}
