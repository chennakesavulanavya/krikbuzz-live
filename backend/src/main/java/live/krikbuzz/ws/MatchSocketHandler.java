package live.krikbuzz.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * Phase A skeleton: sends the "hello" message and then ignores inbound traffic. The feed is read-only, so client
 * messages carry no meaning; they are only size-limited. Replay and live delivery are added in later phases.
 */
@Component
public class MatchSocketHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(MatchSocketHandler.class);

    /** Wire format of the first message on every connection. Field order is the JSON order. */
    public record Hello(String type, String matchId, long since, long serverLastSeq, boolean simulated) {}

    private static final String ATTR_SUBSCRIBER = "subscriber";
    /** Tomcat user property bounding a blocking send, so a stalled peer cannot hold its writer thread forever. */
    private static final String TOMCAT_BLOCKING_SEND_TIMEOUT = "org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT";

    private final ObjectMapper json;
    private final WsProperties props;
    private final MatchHub hub;
    private final BallFeedReader reader;
    private final WsMessages messages;

    public MatchSocketHandler(ObjectMapper json, WsProperties props, MatchHub hub, BallFeedReader reader, WsMessages messages) {
        this.reader = reader;
        this.messages = messages;
        this.json = json;
        this.props = props;
        this.hub = hub;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(props.maxInboundBytes());
        if (session instanceof StandardWebSocketSession s) {
            s.getNativeSession().getUserProperties().put(TOMCAT_BLOCKING_SEND_TIMEOUT, (long) props.sendStallTimeoutMs());
        }
        Map<String, Object> a = session.getAttributes();
        String matchId = (String) a.get(MatchHandshakeInterceptor.ATTR_MATCH_ID);
        try {
            long since = (Long) a.get(MatchHandshakeInterceptor.ATTR_SINCE);
            // The confirmation read happens only if since exceeds what the handshake saw, and BEFORE hello, so hello
            // carries the confirmed sequence. If it cannot be made we know nothing: close 1011, never since_ahead.
            SinceCheck.Result check = SinceCheck.evaluate(since,
                    (Long) a.get(MatchHandshakeInterceptor.ATTR_SERVER_LAST_SEQ), () -> reader.lastSeq(matchId));
            if (check.outcome() == SinceCheck.Outcome.UNAVAILABLE) {
                log.warn("Could not confirm the last sequence for session {}; closing", session.getId());
                close(session, CloseStatus.SERVER_ERROR);
                return;
            }
            Hello hello = new Hello("hello", matchId, since, check.serverLastSeq(), props.simulatedMatchIds().contains(matchId));
            session.sendMessage(new TextMessage(json.writeValueAsString(hello)));   // before the writer exists: single sender
            if (check.outcome() == SinceCheck.Outcome.AHEAD) {
                rejectSinceAhead(session, check.serverLastSeq());                   // nothing is subscribed or created
                return;
            }
            a.put(ATTR_SUBSCRIBER, hub.subscribe(matchId, since, new SessionSink(session)));
        } catch (IOException | RuntimeException e) {   // JsonProcessingException is an IOException
            log.warn("Could not start session {}: {}", session.getId(), e.toString());
            close(session, CloseStatus.SERVER_ERROR);
        }
    }

    /** No subscriber exists, so this thread is the only sender: one best-effort error frame, then close 4409. */
    private void rejectSinceAhead(WebSocketSession session, long serverLastSeq) {
        try {
            session.sendMessage(new TextMessage(messages.sinceAhead(serverLastSeq)));
        } catch (IOException | RuntimeException e) {
            log.debug("since_ahead frame not delivered on session {}: {}", session.getId(), e.toString());
        }
        close(session, new CloseStatus(SinceCheck.CLOSE_SINCE_AHEAD, SinceCheck.CLOSE_REASON_SINCE_AHEAD));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if (message.getPayloadLength() > props.maxInboundBytes()) {
            close(session, CloseStatus.TOO_BIG_TO_PROCESS);
        }
        // otherwise intentionally ignored: clients have nothing to say on a read-only feed
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        close(session, CloseStatus.NOT_ACCEPTABLE);   // 1003: only text frames are supported
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("Transport error on session {}: {}", session.getId(), exception.toString());
        release(session);
        close(session, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        log.debug("Session {} closed: {}", session.getId(), status);
        release(session);
    }

    private static void release(WebSocketSession session) {
        if (session.getAttributes().get(ATTR_SUBSCRIBER) instanceof Subscriber s) s.close();
    }

    private static void close(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) session.close(status);
        } catch (IOException | RuntimeException e) {
            log.debug("Close of session {} failed: {}", session.getId(), e.toString());
        }
    }
}
