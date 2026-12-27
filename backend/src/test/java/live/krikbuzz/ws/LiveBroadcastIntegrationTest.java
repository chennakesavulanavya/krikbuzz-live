package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

/** The real stack: BallService commits to the database, the dispatcher reads it back, real WebSocket clients receive it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LiveBroadcastIntegrationTest {
    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService balls;
    @Autowired MatchHub hub;
    @Autowired ObjectMapper om;

    private String newMatch() {
        String id = "l-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", 20));
        return id;
    }
    private void record(String id, int runs) {
        balls.record(id, new BallInput(null, "Bat", "Bowl", runs, null, null, null, null, null));
    }
    private WsTestClient connect(String id, long since) throws Exception {
        return WsTestClient.connect(URI.create("ws://localhost:" + port + "/ws?matchId=" + id + "&since=" + since), Map.of());
    }
    private JsonNode next(WsTestClient c) throws Exception {
        String m = c.next(5000);
        assertNotNull(m, "timed out waiting for a message");
        return om.readTree(m);
    }
    private void expectLive(WsTestClient c, long lastSeq) throws Exception {
        assertEquals("hello", next(c).get("type").asText());
        JsonNode l = next(c);
        assertEquals("live", l.get("type").asText());
        assertEquals(lastSeq, l.get("lastSeq").asLong());
    }
    private long expectBall(WsTestClient c) throws Exception {
        JsonNode m = next(c);
        assertEquals("ball", m.get("type").asText());
        return m.get("ball").get("seq").asLong();
    }

    @Test void aCommittedBallIsDetectedInTheDatabaseAndBroadcast() throws Exception {
        String id = newMatch();
        WsTestClient c = connect(id, 0);
        expectLive(c, 0);
        record(id, 4);
        JsonNode m = next(c);
        assertEquals("ball", m.get("type").asText());
        JsonNode b = m.get("ball");
        assertEquals(1, b.get("seq").asLong());
        assertEquals(4, b.get("runsBat").asInt());
        assertEquals(4, b.get("totalRuns").asInt());
        assertEquals(0, b.get("over").asInt());
        assertTrue(b.get("legal").asBoolean());
        c.close();
    }

    @Test void manyBallsArriveInAscendingOrder() throws Exception {
        String id = newMatch();
        WsTestClient c = connect(id, 0);
        expectLive(c, 0);
        for (int i = 0; i < 20; i++) record(id, i % 5);
        for (long seq = 1; seq <= 20; seq++) assertEquals(seq, expectBall(c));
        c.close();
    }

    @Test void replayThenLive_andNothingIsDeliveredTwice() throws Exception {
        String id = newMatch();
        for (int i = 0; i < 5; i++) record(id, 1);
        WsTestClient c = connect(id, 2);
        assertEquals("hello", next(c).get("type").asText());
        assertEquals(3, expectBall(c));
        assertEquals(4, expectBall(c));
        assertEquals(5, expectBall(c));
        assertEquals("live", next(c).get("type").asText());
        record(id, 6);
        assertEquals(6, expectBall(c));
        assertNull(c.next(600), "no duplicate of any ball");
        c.close();
    }

    @Test void twoClientsReceiveTheSameStream_andLeavingOneDoesNotAffectTheOther() throws Exception {
        String id = newMatch();
        WsTestClient a = connect(id, 0), b = connect(id, 0);
        expectLive(a, 0);
        expectLive(b, 0);
        assertEquals(2, hub.subscriberCount(id));
        for (int i = 0; i < 3; i++) record(id, 1);
        for (long seq = 1; seq <= 3; seq++) { assertEquals(seq, expectBall(a)); assertEquals(seq, expectBall(b)); }
        a.close();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (hub.subscriberCount(id) != 1 && System.nanoTime() < deadline) Thread.onSpinWait();
        assertEquals(1, hub.subscriberCount(id), "the closed client was unregistered");
        record(id, 2);
        assertEquals(4, expectBall(b));
        b.close();
        deadline = System.nanoTime() + 5_000_000_000L;
        while (hub.hasChannel(id) && System.nanoTime() < deadline) Thread.onSpinWait();
        assertFalse(hub.hasChannel(id), "channel removed after the last client left");
    }

    @Test void twoMatchesAreIndependent() throws Exception {
        String m1 = newMatch(), m2 = newMatch();
        WsTestClient c1 = connect(m1, 0), c2 = connect(m2, 0);
        expectLive(c1, 0);
        expectLive(c2, 0);
        record(m1, 1);
        assertEquals(1, expectBall(c1));
        assertNull(c2.next(600), "match 2 must not receive match 1 balls");
        record(m2, 1);
        record(m2, 1);
        assertEquals(1, expectBall(c2));
        assertEquals(2, expectBall(c2));
        assertNull(c1.next(300));
        c1.close(); c2.close();
    }

    @Test void aClientReconnectingFromItsLastProcessedSeqMissesNothing() throws Exception {
        String id = newMatch();
        WsTestClient first = connect(id, 0);
        expectLive(first, 0);
        for (int i = 0; i < 3; i++) record(id, 1);
        assertEquals(1, expectBall(first));
        assertEquals(2, expectBall(first));
        first.close();                                               // client processed 1..2, then drops
        for (int i = 0; i < 4; i++) record(id, 1);                   // 4..7 while it was away (3 was in flight)
        WsTestClient again = connect(id, 2);
        assertEquals("hello", next(again).get("type").asText());
        for (long seq = 3; seq <= 7; seq++) assertEquals(seq, expectBall(again));
        assertEquals("live", next(again).get("type").asText());
        again.close();
    }
}
