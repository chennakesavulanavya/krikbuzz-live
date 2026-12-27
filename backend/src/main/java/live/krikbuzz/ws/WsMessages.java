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

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode WebSocket message", e);
        }
    }
}
