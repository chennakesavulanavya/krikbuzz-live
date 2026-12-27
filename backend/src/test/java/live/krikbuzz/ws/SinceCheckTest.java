package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The pure C1 decision, driven with fakes: no socket, no database, no timing. */
class SinceCheckTest {
    private final AtomicInteger reads = new AtomicInteger();

    private SinceCheck.Result run(long since, long handshake, long confirmed) {
        return SinceCheck.evaluate(since, handshake, () -> { reads.incrementAndGet(); return confirmed; });
    }

    @Test void sinceEqualToLastSeqIsAcceptedWithoutAnExtraRead() {
        SinceCheck.Result r = run(5, 5, 99);
        assertEquals(SinceCheck.Outcome.ACCEPT, r.outcome());
        assertEquals(5, r.serverLastSeq());
        assertEquals(0, reads.get(), "the normal path must not read the database again");
    }

    @Test void sinceBelowLastSeqIsAcceptedWithoutAnExtraRead() {
        assertEquals(SinceCheck.Outcome.ACCEPT, run(3, 5, 99).outcome());
        assertEquals(0, reads.get());
    }

    @Test void emptyMatchWithSinceZeroIsAcceptedWithoutAnExtraRead() {
        SinceCheck.Result r = run(0, 0, 99);
        assertEquals(SinceCheck.Outcome.ACCEPT, r.outcome());
        assertEquals(0, r.serverLastSeq());
        assertEquals(0, reads.get());
    }

    @Test void emptyMatchWithSinceOneIsAheadAfterExactlyOneConfirmationRead() {
        SinceCheck.Result r = run(1, 0, 0);
        assertEquals(SinceCheck.Outcome.AHEAD, r.outcome());
        assertEquals(0, r.serverLastSeq());
        assertEquals(1, reads.get());
    }

    @Test void sinceAboveLastSeqIsAheadAndCarriesTheConfirmedSequence() {
        SinceCheck.Result r = run(9, 5, 5);
        assertEquals(SinceCheck.Outcome.AHEAD, r.outcome());
        assertEquals(5, r.serverLastSeq());
        assertEquals(1, reads.get());
    }

    @Test void aConfirmationThatHasCaughtUpAcceptsAndReportsTheConfirmedSequence() {
        SinceCheck.Result r = run(6, 5, 6);
        assertEquals(SinceCheck.Outcome.ACCEPT, r.outcome());
        assertEquals(6, r.serverLastSeq(), "hello must carry the confirmed value, not the stale handshake value");
    }

    @Test void aConfirmationStillBehindReportsTheConfirmedNotTheStaleSequence() {
        SinceCheck.Result r = run(9, 5, 7);
        assertEquals(SinceCheck.Outcome.AHEAD, r.outcome());
        assertEquals(7, r.serverLastSeq());
    }

    @Test void aFailedConfirmationIsNeverClassifiedAsSinceAhead() {
        SinceCheck.Result r = SinceCheck.evaluate(9, 5, () -> { throw new IllegalStateException("db down: secret detail"); });
        assertEquals(SinceCheck.Outcome.UNAVAILABLE, r.outcome());
    }

    @Test void theCursorIsNeverClamped() {
        // The decision returns only accept/ahead/unavailable plus the SERVER's sequence; the client's since is never rewritten.
        assertEquals(SinceCheck.Outcome.AHEAD, run(Long.MAX_VALUE, 5, 5).outcome());
    }
}
