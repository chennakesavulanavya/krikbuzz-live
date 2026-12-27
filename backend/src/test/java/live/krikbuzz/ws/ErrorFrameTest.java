package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** C2: exact public error envelopes and the internal-reason -> public-code mapping. */
class ErrorFrameTest {
    private final WsMessages codec = new WsMessages(new ObjectMapper());

    @Test
    void everyPublicCodeHasTheExactEnvelope() {
        assertEquals("{\"type\":\"error\",\"code\":\"slow_consumer\",\"message\":\"client is not keeping up with the feed\",\"retry\":true,\"closeCode\":1013}",
                codec.error(ErrorCode.SLOW_CONSUMER));
        assertEquals("{\"type\":\"error\",\"code\":\"feed_error\",\"message\":\"the live feed is temporarily unavailable\",\"retry\":true,\"closeCode\":1011}",
                codec.error(ErrorCode.FEED_ERROR));
        assertEquals("{\"type\":\"error\",\"code\":\"server_shutdown\",\"message\":\"server is shutting down\",\"retry\":true,\"closeCode\":1001}",
                codec.error(ErrorCode.SERVER_SHUTDOWN));
        assertEquals("{\"type\":\"error\",\"code\":\"internal_error\",\"message\":\"internal server error\",\"retry\":true,\"closeCode\":1011}",
                codec.error(ErrorCode.INTERNAL_ERROR));
    }

    @Test
    void invalidMessageIsNotAPublicCode() {
        for (ErrorCode c : ErrorCode.values()) assertNotEquals("invalid_message", c.code);
        assertEquals(4, ErrorCode.values().length);
    }

    @Test
    void messagesAreFixedAndLeakNothing() {
        for (ErrorCode c : ErrorCode.values()) {
            String m = c.message.toLowerCase();
            for (String bad : new String[] {"exception", "sql", "jdbc", "at live.", "stack", "password", "secret", "token", "/"}) {
                assertFalse(m.contains(bad), c + " leaks " + bad);
            }
        }
    }

    @Test
    void closeCodesInFramesMatchTheCloseFrames() {
        for (FailureReason r : FailureReason.values()) {
            if (r.errorCode != null) assertEquals(r.closeCode, r.errorCode.closeCode, r.name());
        }
    }

    @Test
    void reasonMapping() {
        Map<FailureReason, ErrorCode> expected = Map.of(
                FailureReason.SLOW_CONSUMER, ErrorCode.SLOW_CONSUMER,
                FailureReason.BUFFER_OVERFLOW, ErrorCode.SLOW_CONSUMER,
                FailureReason.FEED_ERROR, ErrorCode.FEED_ERROR,
                FailureReason.SHUTDOWN, ErrorCode.SERVER_SHUTDOWN,
                FailureReason.INTERNAL, ErrorCode.INTERNAL_ERROR,
                FailureReason.START_FAILED, ErrorCode.INTERNAL_ERROR);
        expected.forEach((r, c) -> assertSame(c, r.errorCode, r.name()));
        assertNull(FailureReason.SEND_ERROR.errorCode);              // socket already broken: nothing to send on it
        assertNull(FailureReason.CLIENT_CLOSED.errorCode);           // peer is gone
    }

    @Test
    void closeCodesAndTextsAreUnchangedAndOverflowKeepsItsText() {
        assertEquals(1013, FailureReason.SLOW_CONSUMER.closeCode);
        assertEquals("slow_consumer", FailureReason.SLOW_CONSUMER.closeText);
        assertEquals(1013, FailureReason.BUFFER_OVERFLOW.closeCode);
        assertEquals("overflow", FailureReason.BUFFER_OVERFLOW.closeText);
        assertEquals(1011, FailureReason.SEND_ERROR.closeCode);
        assertEquals(1011, FailureReason.FEED_ERROR.closeCode);
        assertEquals(1001, FailureReason.SHUTDOWN.closeCode);
        assertEquals("server_shutdown", FailureReason.SHUTDOWN.closeText);
        assertEquals(1011, FailureReason.INTERNAL.closeCode);
        assertEquals(1011, FailureReason.START_FAILED.closeCode);
    }

    @Test
    void c1SinceAheadFrameIsByteCompatible() {
        assertEquals("{\"type\":\"error\",\"code\":\"since_ahead\",\"message\":\"since is ahead of the server's last sequence\","
                + "\"retry\":false,\"closeCode\":4409,\"serverLastSeq\":7}", codec.sinceAhead(7));
    }
}
