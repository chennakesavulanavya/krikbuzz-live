package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;

/** Shared machinery of the TF-94 spike: builds a subscriber whose writer is blocked in a real socket send. */
abstract class StalledPeerSpikeBase {
    /** Test-only: shrinks the server connector's send buffer so a stalled peer saturates with little data. */
    @TestConfiguration
    static class TxBufferTuning {
        @Bean WebServerFactoryCustomizer<TomcatServletWebServerFactory> smallSendBuffer() {
            return f -> f.addConnectorCustomizers(c -> c.setProperty("socket.txBufSize", "4096"));
        }
    }

    static final int RECEIVE_BUFFER = 1024;
    static final int PRELOAD = 3000;
    static final int MAX_BALLS = 16000;
    static final String COMMENTARY = "x".repeat(900);          // legitimate field (max 1000): bigger frames, fewer balls needed
    static final BallInput BALL = new BallInput(null, "Bat", "Bowl", 0, null, null, null, null, COMMENTARY);

    @LocalServerPort int port;
    @Autowired MatchRepository matches;
    @Autowired BallService balls;
    @Autowired MatchHub hub;
    @Autowired ObjectMapper om;

    record Blocked(String id, StalledPeer peer, Subscriber sub, Thread writer, long ballsRecorded, int frameBytes,
            long blockedSinceNanos, Thread.State blockedState, String stackHead, int peerAvailable, long setupMillis) {}

    static void say(String fmt, Object... args) { System.out.println("SPIKE|" + String.format(fmt, args)); }

    static String tomcatVersion() {
        return org.apache.catalina.util.ServerInfo.getServerInfo() + " (number " + org.apache.catalina.util.ServerInfo.getServerNumber() + ")";
    }

    static void sleepMs(long ms) { LockSupport.parkNanos(ms * 1_000_000L); }

    long record(String id, int count) {
        long t = System.nanoTime();
        for (int i = 0; i < count; i++) balls.record(id, BALL);
        return (System.nanoTime() - t) / 1_000_000L;
    }

    int measureFrameBytes(String id, long since) throws Exception {
        WsTestClient c = WsTestClient.connect(URI.create("ws://localhost:" + port + "/ws?matchId=" + id + "&since=" + since), Map.of());
        try {
            assertNotNull(c.next(5000), "hello");
            String ball = c.next(5000);
            assertNotNull(ball, "ball frame");
            return ball.getBytes(StandardCharsets.UTF_8).length;
        } finally { c.close(); }
    }

    /** True while the writer is parked inside Tomcat's WebSocket send path. */
    static boolean inTomcatSend(Thread w) {
        Thread.State st = w.getState();
        if (st != Thread.State.WAITING && st != Thread.State.TIMED_WAITING && st != Thread.State.BLOCKED) return false;
        for (StackTraceElement e : w.getStackTrace()) {
            if (e.getClassName().startsWith("org.apache.tomcat.websocket")) return true;
        }
        return false;
    }

    static String stackHead(Thread w, int n) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = w.getStackTrace();
        for (int i = 0; i < Math.min(n, st.length); i++) sb.append(i == 0 ? "" : " <- ").append(st[i].getClassName().replaceAll(".*\\.", "")).append('.').append(st[i].getMethodName());
        return sb.toString();
    }

    /** @return nanoTime of the first sample of a 600 ms run during which the writer never left the send path, or -1 */
    static long awaitBlocked(Thread w, long maxMillis) {
        long end = System.nanoTime() + maxMillis * 1_000_000L;
        int consecutive = 0;
        long since = 0;
        while (System.nanoTime() - end < 0 && w.isAlive()) {
            if (inTomcatSend(w)) {
                if (consecutive++ == 0) since = System.nanoTime();
                if (consecutive >= 30) return since;
            } else consecutive = 0;
            sleepMs(20);
        }
        return -1;
    }

    /** Builds the blocked-writer situation, or returns null (and cleans up) if the buffers could not be saturated. */
    Blocked establish(String label) throws Exception {
        long t0 = System.nanoTime();
        String id = "sp-" + UUID.randomUUID().toString().substring(0, 8);
        matches.save(new Match(id, "A", "B", 1_000_000));                // an innings that cannot end during the experiment
        long recMs = record(id, PRELOAD);
        int frameBytes = measureFrameBytes(id, PRELOAD - 1);
        StalledPeer peer = StalledPeer.connect(port, "/ws?matchId=" + id + "&since=0", RECEIVE_BUFFER);
        try {
            StalledPeer.Frame hello = peer.readFrame(5000);
            assertNotNull(hello, "hello");
            assertEquals("hello", om.readTree(hello.text()).get("type").asText());
            long deadline = System.nanoTime() + 5_000_000_000L;
            List<Subscriber> subs = hub.subscribersOf(id);
            while (subs.size() != 1 && System.nanoTime() - deadline < 0) { sleepMs(10); subs = hub.subscribersOf(id); }
            assertEquals(1, subs.size(), "exactly one subscriber");
            Subscriber sub = subs.get(0);
            Thread writer = null;
            while ((writer = sub.writerThread()) == null && System.nanoTime() - deadline < 0) sleepMs(10);
            assertNotNull(writer, "writer thread");

            long total = PRELOAD;
            long since = awaitBlocked(writer, 25_000);
            while (since < 0 && total < MAX_BALLS && writer.isAlive()) {
                record(id, 1000);
                total += 1000;
                since = awaitBlocked(writer, 5_000);
            }
            if (since < 0) {
                say("%s: NOT SATURATED after %d balls (frame %d bytes, ~%d KB offered); writer alive=%s state=%s",
                        label, total, frameBytes, total * frameBytes / 1024, writer.isAlive(), writer.getState());
                cleanup(id, peer, writer);
                return null;
            }
            Blocked b = new Blocked(id, peer, sub, writer, total, frameBytes, since, writer.getState(), stackHead(writer, 8),
                    peer.available(), (System.nanoTime() - t0) / 1_000_000L);
            say("%s: BLOCKED after %d balls (frame=%d bytes, <=%d KB offered, record rate %d balls/s for the preload); "
                            + "writerState=%s peerRecvBufRequested=%d effective=%d peerAvailable=%d setupMs=%d",
                    label, total, frameBytes, total * frameBytes / 1024, PRELOAD * 1000L / Math.max(1, recMs), b.blockedState,
                    RECEIVE_BUFFER, peer.effectiveReceiveBuffer, b.peerAvailable, b.setupMillis);
            say("%s: writer stack head: %s", label, b.stackHead);
            return b;
        } catch (Throwable t) {
            peer.close();
            throw t;
        }
    }

    /** Dispatcher must keep serving other clients of the same match while one peer is stalled. */
    void assertDispatcherStillServesOthers(String id) throws Exception {
        long last = balls.score(id).lastSeq();
        WsTestClient healthy = WsTestClient.connect(URI.create("ws://localhost:" + port + "/ws?matchId=" + id + "&since=" + last), Map.of());
        try {
            assertEquals("hello", om.readTree(healthy.next(5000)).get("type").asText());
            assertEquals("live", om.readTree(healthy.next(5000)).get("type").asText());
            for (int i = 0; i < 3; i++) balls.record(id, BALL);
            for (long seq = last + 1; seq <= last + 3; seq++) {
                String m = healthy.next(5000);
                assertNotNull(m, "healthy client missed ball " + seq + " while another peer was blocked");
                JsonNode n = om.readTree(m);
                assertEquals(seq, n.get("ball").get("seq").asLong());
            }
        } finally { healthy.close(); }
    }

    /** Always leaves nothing behind: closes the socket, retires subscribers, and requires the writer to end. */
    void cleanup(String id, StalledPeer peer, Thread writer) {
        peer.close();
        for (Subscriber s : hub.subscribersOf(id)) s.close();
        if (writer != null) {
            try { writer.join(java.time.Duration.ofSeconds(8)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (writer.isAlive()) {
                say("CLEANUP: writer STILL ALIVE 8 s after the peer socket was closed and the subscriber closed: state=%s stack=%s",
                        writer.getState(), stackHead(writer, 8));
                writer.interrupt();
                try { writer.join(java.time.Duration.ofSeconds(5)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            assertFalse(writer.isAlive(), "leaked blocked writer thread");
        }
    }

    void cleanup(Blocked b) { cleanup(b.id(), b.peer(), b.writer()); }
}
