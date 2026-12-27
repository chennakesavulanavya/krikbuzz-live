package live.krikbuzz.ws;

import java.io.IOException;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** Adapts a Spring WebSocketSession. write() is only ever called from that subscriber's single writer thread. */
final class SessionSink implements OutboundSink {
    private final WebSocketSession session;

    SessionSink(WebSocketSession session) {
        this.session = session;
    }

    @Override
    public void write(String json) throws IOException {
        session.sendMessage(new TextMessage(json));
    }

    @Override
    public void close(int code, String reason) {
        try {
            session.close(new CloseStatus(code, reason));
        } catch (IOException | RuntimeException e) {
            // already closed or peer gone: nothing more to do
        }
    }
}
