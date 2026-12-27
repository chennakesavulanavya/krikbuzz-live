package live.krikbuzz.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import live.krikbuzz.match.BallView;
import org.springframework.stereotype.Component;

/** JSON encoding of server-to-client messages (ball payload is the M2 BallView). */
@Component
public class WsMessages {
    record BallMessage(String type, BallView ball) {}
    record LiveMessage(String type, long lastSeq) {}
    record ErrorMessage(String type, String code, String message, boolean retry, int closeCode) {}
    record SinceAheadMessage(String type, String code, String message, boolean retry, int closeCode, long serverLastSeq) {}

    private final ObjectMapper json;

    public WsMessages(ObjectMapper json) {
        this.json = json;
    }

    public String ball(BallView ball) {
        return write(new BallMessage("ball", ball));
    }

    public String live(long lastSeq) {
        return write(new LiveMessage("live", lastSeq));
    }

    /** Phase C1 error frame; sent once, right before the connection is closed with 4409. */
    public String sinceAhead(long serverLastSeq) {
        return write(new SinceAheadMessage("error", SinceCheck.CLOSE_REASON_SINCE_AHEAD,
                "since is ahead of the server's last sequence", false, SinceCheck.CLOSE_SINCE_AHEAD, serverLastSeq));
    }

    /** Phase C2 terminal error frame: fixed text per code, never derived from an exception. */
    public String error(ErrorCode e) {
        return write(new ErrorMessage("error", e.code, e.message, e.retry, e.closeCode));
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode WebSocket message", e);
        }
    }
}
