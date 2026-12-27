package live.krikbuzz.match;

/** The submitted delivery breaks a cricket rule (HTTP 400). */
public class InvalidBallException extends RuntimeException {
    public InvalidBallException(String m) { super(m); }
}
