package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WebSocketHandshakeTest {
    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService balls;
    @Autowired ObjectMapper om;

    private URI uri(String query) { return URI.create("ws://localhost:" + port + "/ws" + query); }

    private String newMatchWithBalls(int n) {
        String id = "w-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", 20));
        for (int i = 0; i < n; i++) balls.record(id, new BallInput(null, "Bat", "Bowl", 1, null, null, null, null, null));
        return id;
    }

    private int rejectedStatus(String query, Map<String, String> headers) throws Exception {
        return assertThrows(WsTestClient.HandshakeRejected.class, () -> WsTestClient.connect(uri(query), headers)).status;
    }

    // 1 + 7 + 8
    @Test void validHandshakeSucceedsAndHelloHasExactlyTheDocumentedFields() throws Exception {
        String id = newMatchWithBalls(3);
        WsTestClient c = WsTestClient.connect(uri("?matchId=" + id + "&since=2"), Map.of());   // no credentials: anonymous
        String text = c.next(5000);
        assertNotNull(text, "hello not received");
        JsonNode h = om.readTree(text);
        assertEquals(List.of("type", "matchId", "since", "serverLastSeq", "simulated"), List.copyOf(iterate(h)));
        assertEquals("hello", h.get("type").asText());
        assertEquals(id, h.get("matchId").asText());
        assertEquals(2, h.get("since").asLong());
        assertEquals(3, h.get("serverLastSeq").asLong());
        assertFalse(h.get("simulated").asBoolean());
        c.close();
    }

    private static List<String> iterate(JsonNode n) {
        var names = new java.util.ArrayList<String>();
        n.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test void sinceDefaultsToZeroAndDemoMatchIsReportedSimulated() throws Exception {
        WsTestClient c = WsTestClient.connect(uri("?matchId=demo"), Map.of());
        JsonNode h = om.readTree(c.next(5000));
        assertEquals("demo", h.get("matchId").asText());
        assertEquals(0, h.get("since").asLong());
        assertTrue(h.get("simulated").asBoolean());
        assertTrue(h.get("serverLastSeq").asLong() >= 0);
        c.close();
    }

    // 8
    @Test void anonymousAndGarbageCredentialsBothConnect() throws Exception {
        WsTestClient a = WsTestClient.connect(uri("?matchId=demo"), Map.of());
        assertNotNull(a.next(5000));
        WsTestClient b = WsTestClient.connect(uri("?matchId=demo"), Map.of("Authorization", "Bearer not.a.jwt"));
        assertNotNull(b.next(5000));
        a.close(); b.close();
    }

    // 2
    @Test void missingOrMalformedMatchIdIs400() throws Exception {
        assertEquals(400, rejectedStatus("", Map.of()));
        assertEquals(400, rejectedStatus("?since=1", Map.of()));
        assertEquals(400, rejectedStatus("?matchId=", Map.of()));
        assertEquals(400, rejectedStatus("?matchId=a%20b", Map.of()));
        assertEquals(400, rejectedStatus("?matchId=" + "x".repeat(41), Map.of()));
        assertEquals(400, rejectedStatus("?matchId=demo&matchId=demo", Map.of()));
    }

    // 3
    @Test void nonNumericSinceIs400() throws Exception {
        for (String bad : List.of("abc", "1.5", "", "0x10", "99999999999999999999", "1&since=2")) {
            assertEquals(400, rejectedStatus("?matchId=demo&since=" + bad, Map.of()), "since=" + bad);
        }
    }

    // 4
    @Test void negativeSinceIs400() throws Exception {
        assertEquals(400, rejectedStatus("?matchId=demo&since=-1", Map.of()));
        assertEquals(400, rejectedStatus("?matchId=demo&since=-0", Map.of()));
    }

    // 5
    @Test void unknownMatchIs404BeforeUpgrade() throws Exception {
        assertEquals(404, rejectedStatus("?matchId=nope-" + UUID.randomUUID().toString().substring(0, 8), Map.of()));
    }

    // 6
    @Test void disallowedOriginIs403_evenForAnUnknownMatch_andAllowedOriginConnects() throws Exception {
        Map<String, String> evil = Map.of("Origin", "http://evil.example");
        assertEquals(403, rejectedStatus("?matchId=demo", evil));
        assertEquals(403, rejectedStatus("?matchId=does-not-exist", evil), "origin must be checked before match lookup");
        WsTestClient ok = WsTestClient.connect(uri("?matchId=demo"), Map.of("Origin", "http://localhost:5173"));
        assertNotNull(ok.next(5000));
        ok.close();
    }

    @Test void rejectionsAreJsonErrorBodiesOnAPlainHttpResponse() throws Exception {
        String resp = rawHandshake("/ws?matchId=nope-zzz");
        assertTrue(resp.startsWith("HTTP/1.1 404"), resp);
        assertTrue(resp.toLowerCase().contains("content-type: application/json"), resp);
        // the body is HTTP-chunked ("25\r\n{...}\r\n0"), so take the JSON object out of the framing
        JsonNode body = om.readTree(resp.substring(resp.indexOf('{'), resp.lastIndexOf('}') + 1));
        assertTrue(body.get("error").asText().contains("Match not found"));
        assertFalse(resp.contains("101 Switching"), "must not upgrade");
    }

    private String rawHandshake(String path) throws Exception {
        try (Socket s = new Socket("localhost", port)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost:" + port + "\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024]; int n;
            try { while ((n = s.getInputStream().read(buf)) > 0) out.write(buf, 0, n); } catch (java.net.SocketTimeoutException ignored) {}
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    // 9
    @Test void oversizedInboundTextClosesWith1009_smallOnesAreIgnored_binaryIsRefused() throws Exception {
        WsTestClient small = WsTestClient.connect(uri("?matchId=demo"), Map.of());
        assertNotNull(small.next(5000));                                   // hello
        assertEquals("live", om.readTree(small.next(5000)).get("type").asText());   // demo has no balls: live follows at once
        small.sendText("hi there");
        small.sendText("x".repeat(1024));                                  // exactly at the limit: still allowed
        assertNull(small.next(600), "inbound messages must not produce any reply");
        assertTrue(small.isOpen(), "small inbound messages must not close the session");
        small.sendText("x".repeat(2048));
        assertEquals(1009, small.closeCode.get(5, TimeUnit.SECONDS));

        WsTestClient bin = WsTestClient.connect(uri("?matchId=demo"), Map.of());
        assertNotNull(bin.next(5000));
        bin.sendBinary(new byte[] {1, 2, 3});
        assertEquals(1003, bin.closeCode.get(5, TimeUnit.SECONDS));
    }

    /** Phase A asserted "hello only". With Phase B the feed follows hello: replay, then live (adjusted, not weakened). */
    @Test void helloIsAlwaysTheFirstMessage_thenReplayThenLive() throws Exception {
        String id = newMatchWithBalls(3);
        WsTestClient c = WsTestClient.connect(uri("?matchId=" + id + "&since=0"), Map.of());
        assertEquals("hello", om.readTree(c.next(5000)).get("type").asText());
        for (long seq = 1; seq <= 3; seq++) {
            JsonNode m = om.readTree(c.next(5000));
            assertEquals("ball", m.get("type").asText());
            assertEquals(seq, m.get("ball").get("seq").asLong());
        }
        JsonNode live = om.readTree(c.next(5000));
        assertEquals("live", live.get("type").asText());
        assertEquals(3, live.get("lastSeq").asLong());
        assertNull(c.next(500), "nothing further without new balls");
        c.close();
    }

    @Test void abruptDisconnectDoesNotAffectLaterConnections() throws Exception {
        for (int i = 0; i < 5; i++) {
            WsTestClient c = WsTestClient.connect(uri("?matchId=demo"), Map.of());
            assertNotNull(c.next(5000));
            c.close();
        }
        WsTestClient last = WsTestClient.connect(uri("?matchId=demo"), Map.of());
        assertNotNull(last.next(5000));
        last.close();
    }
}
