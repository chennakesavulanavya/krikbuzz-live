package live.krikbuzz.match;

/** The innings has ended (all out or overs bowled); HTTP 409. */
public class InningsCompleteException extends RuntimeException {
    public InningsCompleteException(String m) { super(m); }
}
