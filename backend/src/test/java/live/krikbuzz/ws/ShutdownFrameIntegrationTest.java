package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/** C2 over a real WebSocket: hub shutdown tells a healthy reading client why, then closes 1001. Own context (shutdown is final). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "c2.shutdown.test=true")
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ShutdownFrameIntegrationTest {
    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService balls;
    @Autowired ObjectMapper om;
    @Autowired MatchHub hub;

    @Test
    void shutdownSendsServerShutdownThenCloses1001() throws Exception {
        String id = "c2-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", 20));
        balls.record(id, new BallInput(null, "Bat", "Bowl", 1, null, null, null, null, null));
        WsTestClient c = WsTestClient.connect(URI.create("ws://localhost:" + port + "/ws?matchId=" + id + "&since=0"), Map.of());
        assertEquals("hello", om.readTree(c.next(5000)).get("type").asText(), "hello stays first");
        assertEquals("ball", om.readTree(c.next(5000)).get("type").asText());
        hub.shutdown();
        assertEquals(1001, c.closeCode.get(10, TimeUnit.SECONDS));
        assertEquals("server_shutdown", c.closeReason.get(1, TimeUnit.SECONDS));
        List<JsonNode> rest = new ArrayList<>();
        String m;
        while ((m = c.messages.poll()) != null) rest.add(om.readTree(m));
        assertFalse(rest.isEmpty(), "terminal frame arrived before the close");
        JsonNode last = rest.get(rest.size() - 1);
        assertEquals("error", last.get("type").asText());
        assertEquals("server_shutdown", last.get("code").asText());
        assertTrue(last.get("retry").asBoolean());
        assertEquals(1001, last.get("closeCode").asInt());
        assertEquals(1, rest.stream().filter(n -> n.get("type").asText().equals("error")).count());
    }
}
