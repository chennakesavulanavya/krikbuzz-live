package live.krikbuzz.ws;

import java.util.function.LongSupplier;

/**
 * Phase C1: decides whether a client's {@code since} cursor can be served. {@code since=N} means "I have processed
 * every ball through N", so N must not exceed the highest committed sequence.
 *
 * <p>The handshake already read the match's last sequence. A client can only hold a cursor for a ball that was committed
 * before it connected, and sequences only grow, so that value is normally enough and the normal path costs no extra read.
 * Only when {@code since} exceeds it is a fresh confirmation read made, which removes any doubt caused by a commit that
 * landed between the handshake and now. The cursor is never clamped.
 */
final class SinceCheck {
    /** WebSocket close code for a cursor ahead of the server (application range 4000-4999). */
    static final int CLOSE_SINCE_AHEAD = 4409;
    static final String CLOSE_REASON_SINCE_AHEAD = "since_ahead";

    enum Outcome { ACCEPT, AHEAD, UNAVAILABLE }

    /** @param serverLastSeq the sequence the decision rests on (meaningless for UNAVAILABLE) */
    record Result(Outcome outcome, long serverLastSeq) {}

    private SinceCheck() {}

    static Result evaluate(long since, long handshakeLastSeq, LongSupplier confirmationRead) {
        if (since <= handshakeLastSeq) return new Result(Outcome.ACCEPT, handshakeLastSeq);
        long confirmed;
        try {
            confirmed = confirmationRead.getAsLong();
        } catch (RuntimeException e) {
            return new Result(Outcome.UNAVAILABLE, handshakeLastSeq);   // no evidence either way: never call it since_ahead
        }
        return new Result(since <= confirmed ? Outcome.ACCEPT : Outcome.AHEAD, confirmed);
    }
}
