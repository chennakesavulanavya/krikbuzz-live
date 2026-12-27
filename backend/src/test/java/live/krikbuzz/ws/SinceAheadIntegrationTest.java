package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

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
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Phase C1 over a real WebSocket. The confirmation read is steered through a spy on the feed reader. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SinceAheadIntegrationTest {
    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService balls;
    @Autowired ObjectMapper om;
    @Autowired MatchHub hub;
    @MockitoSpyBean DbBallFeedReader reader;

    private static final BallInput BALL = new BallInput(null, "Bat", "Bowl", 1, null, null, null, null, null);

    private String newMatch(int ballCount) {
        String id = "c1-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", 20));
        for (int i = 0; i < ballCount; i++) balls.record(id, BALL);
        return id;
    }

    private WsTestClient connect(String id, long since) throws Exception {
        return WsTestClient.connect(URI.create("ws://localhost:" + port + "/ws?matchId=" + id + "&since=" + since), Map.of());
    }

    private JsonNode next(WsTestClient c) throws Exception {
        String m = c.next(5000);
        assertNotNull(m, "expected a message");
        return om.readTree(m);
    }

    private List<JsonNode> drainUntilClosed(WsTestClient c) throws Exception {
        c.closeCode.get(5, TimeUnit.SECONDS);
        List<JsonNode> all = new ArrayList<>();
        String m;
        while ((m = c.messages.poll()) != null) all.add(om.readTree(m));
        return all;
    }

    private void assertRejectedWithSinceAhead(WsTestClient c, String id, long expectedServerLastSeq) throws Exception {
        List<JsonNode> frames = drainUntilClosed(c);
        assertEquals(2, frames.size(), "only hello and the error frame, nothing else: " + frames);
        assertEquals("hello", frames.get(0).get("type").asText(), "hello is the first application frame");
        assertEquals(expectedServerLastSeq, frames.get(0).get("serverLastSeq").asLong());
        JsonNode e = frames.get(1);
        assertEquals(List.of("type", "code", "message", "retry", "closeCode", "serverLastSeq"), fieldNames(e));
        assertEquals("error", e.get("type").asText());
        assertEquals("since_ahead", e.get("code").asText());
        assertFalse(e.get("retry").asBoolean());
        assertEquals(4409, e.get("closeCode").asInt());
        assertEquals(expectedServerLastSeq, e.get("serverLastSeq").asLong());
        assertEquals(4409, c.closeCode.get().intValue());
        assertEquals("since_ahead", c.closeReason.get(5, TimeUnit.SECONDS));
        assertFalse(hub.hasChannel(id), "no channel or dispatcher for a rejected connection");
        assertEquals(0, hub.subscriberCount(id));
    }

    private static List<String> fieldNames(JsonNode n) {
        List<String> names = new ArrayList<>();
        n.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test void sinceEqualToLastSeqIsAccepted_helloThenLiveOnly() throws Exception {
        String id = newMatch(3);
        WsTestClient c = connect(id, 3);
        JsonNode hello = next(c);
        assertEquals("hello", hello.get("type").asText());
        assertEquals(3, hello.get("serverLastSeq").asLong());
        assertEquals("live", next(c).get("type").asText());
        assertEquals(1, hub.subscriberCount(id));
        c.close();
    }

    @Test void sinceBelowLastSeqIsAccepted_replaysTheMissingBalls() throws Exception {
        String id = newMatch(3);
        WsTestClient c = connect(id, 1);
        assertEquals("hello", next(c).get("type").asText());
        assertEquals(2, next(c).get("ball").get("seq").asLong());
        assertEquals(3, next(c).get("ball").get("seq").asLong());
        assertEquals("live", next(c).get("type").asText());
        c.close();
    }

    @Test void sinceAboveLastSeqIsRejectedWithSinceAheadAndClose4409() throws Exception {
        String id = newMatch(3);
        assertRejectedWithSinceAhead(connect(id, 4), id, 3);
    }

    @Test void emptyMatchWithSinceZeroIsAccepted() throws Exception {
        String id = newMatch(0);
        WsTestClient c = connect(id, 0);
        JsonNode hello = next(c);
        assertEquals("hello", hello.get("type").asText());
        assertEquals(0, hello.get("serverLastSeq").asLong());
        assertEquals("live", next(c).get("type").asText());
        c.close();
    }

    @Test void emptyMatchWithSinceOneIsRejected() throws Exception {
        String id = newMatch(0);
        assertRejectedWithSinceAhead(connect(id, 1), id, 0);
    }

    @Test void aConfirmationReadThatHasCaughtUpAcceptsAndHelloCarriesTheConfirmedSequence() throws Exception {
        String id = newMatch(3);                                       // the handshake will see 3
        doAnswer(inv -> { balls.record(id, BALL); return inv.callRealMethod(); })   // ball 4 commits right before the confirmation read
                .doCallRealMethod().when(reader).lastSeq(id);
        WsTestClient c = connect(id, 4);
        JsonNode hello = next(c);
        assertEquals("hello", hello.get("type").asText(), "hello is the first application frame");
        assertEquals(4, hello.get("serverLastSeq").asLong(), "hello reflects the confirmation read, not the stale handshake value");
        assertEquals(4, hello.get("since").asLong());
        assertEquals("live", next(c).get("type").asText());
        assertEquals(1, hub.subscriberCount(id));
        c.close();
    }

    @Test void aConfirmationReadStillBehindRejectsAndReportsTheConfirmedSequence() throws Exception {
        String id = newMatch(3);
        doAnswer(inv -> { balls.record(id, BALL); return inv.callRealMethod(); })   // the server moves on to 4, still short of 9
                .doCallRealMethod().when(reader).lastSeq(id);
        assertRejectedWithSinceAhead(connect(id, 9), id, 4);
    }

    @Test void aFailedConfirmationReadCloses1011_neverSinceAhead_andLeaksNothing() throws Exception {
        String id = newMatch(3);
        doThrow(new DataAccessResourceFailureException("secret-jdbc-detail")).when(reader).lastSeq(id);
        WsTestClient c = connect(id, 9);
        assertEquals(1011, c.closeCode.get(5, TimeUnit.SECONDS).intValue());
        assertNotEquals(4409, c.closeCode.get().intValue());
        assertTrue(c.messages.isEmpty(), "no application frame at all: " + c.messages);
        String reason = c.closeReason.get(5, TimeUnit.SECONDS);
        assertTrue(reason == null || !reason.contains("secret"), "close reason must not leak: " + reason);
        assertFalse(hub.hasChannel(id));
        assertEquals(0, hub.subscriberCount(id));
    }

    @Test void aRejectedConnectionChangesNoMatchOrBallData() throws Exception {
        String id = newMatch(3);
        long ballsBefore = balls.since(id, 0, 1000).size();
        long lastSeqBefore = matches.findById(id).orElseThrow().getLastSeq();
        assertRejectedWithSinceAhead(connect(id, 50), id, 3);
        assertEquals(ballsBefore, balls.since(id, 0, 1000).size());
        assertEquals(lastSeqBefore, matches.findById(id).orElseThrow().getLastSeq());
        assertEquals(3, balls.score(id).lastSeq());
    }

    @Test void aMatchStaysServableAfterARejection_andLaterBallsAreNotSwallowed() throws Exception {
        String id = newMatch(3);
        assertRejectedWithSinceAhead(connect(id, 4), id, 3);
        WsTestClient c = connect(id, 3);                               // a correct client right after
        assertEquals("hello", next(c).get("type").asText());
        assertEquals("live", next(c).get("type").asText());
        balls.record(id, BALL);
        assertEquals(4, next(c).get("ball").get("seq").asLong());
        c.close();
    }
}
