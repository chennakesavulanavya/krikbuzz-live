package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * TF-94. The writer blocks inside a real socket send to a peer that stopped reading. The application's own deadlines are
 * kept out of the picture: the outbound queue is far larger than the whole experiment (so no SLOW_CONSUMER from a full
 * queue) and the replay never waits for queue space. send-stall-timeout-ms (also the value handed to Tomcat as
 * BLOCKING_SEND_TIMEOUT) defaults to 1500 ms (override with -Dspike.timeout=...); Tomcat's own default is far larger, so the time to the first send failure tells the
 * two apart. The test records measurements; it asserts only invariants.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "krikbuzz.ws.send-stall-timeout-ms=${spike.timeout:1500}", "krikbuzz.ws.outbound-queue-capacity=100000",
        "krikbuzz.ws.handoff-buffer-capacity=100000"})
@ActiveProfiles("test")
@Import(StalledPeerSpikeBase.TxBufferTuning.class)
class StalledPeerBlockingSendSpikeTest extends StalledPeerSpikeBase {
    @Value("${krikbuzz.ws.send-stall-timeout-ms}") int configuredTimeoutMs;

    @RepeatedTest(2)
    void tf94_blockingSendTimeoutVersusApplicationDeadlines() throws Exception {
        say("TF-94 runtime Tomcat: %s ; configured send timeout=%d ms; outbound queue=100000", tomcatVersion(), configuredTimeoutMs);
        Blocked b = establish("TF-94");
        assertNotNull(b, "could not saturate the socket buffers within the ball budget (see SPIKE output)");
        try {
            long end = System.nanoTime() + 45_000_000_000L;
            while (b.sub().failure() == null && b.writer().isAlive() && System.nanoTime() - end < 0) {
                LockSupport.parkNanos(10_000_000L);
            }
            long ms = (System.nanoTime() - b.blockedSinceNanos()) / 1_000_000L;
            boolean timedOut = b.sub().failure() == null && b.writer().isAlive();
            say("TF-94: observation ended %d ms after the first blocked sample (note: detection itself needs a 600 ms window); "
                            + "failure=%s sentSeq=%d writerAlive=%s writerState=%s subscribersRegistered=%d withinWindow=%s",
                    ms, b.sub().failure(), b.sub().sentSeq(), b.writer().isAlive(), b.writer().getState(),
                    hub.subscribersOf(b.id()).size(), !timedOut);
            say("TF-94: blockedWriterState=%s (TIMED_WAITING = a timed wait, WAITING = untimed)", b.blockedState());
            StalledPeer.Drain d = b.peer().drain(10_000);
            say("TF-94: client after resuming to read: %s", d);
            assertDispatcherStillServesOthers(b.id());
        } finally {
            cleanup(b);
        }
    }
}
