package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.WebSocketSession;

/**
 * C2 grace path against a real Tomcat session whose peer has stopped reading (writer parked inside a blocking send).
 * Observed from the outside only: the real WebSocketSession's isOpen(), the writer thread's state and interrupt flag.
 * Nothing is asserted about what the stalled peer receives (it is not promised a terminal or close frame).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "krikbuzz.ws.send-stall-timeout-ms=4000", "krikbuzz.ws.terminal-grace-ms=500",
        "krikbuzz.ws.outbound-queue-capacity=100000", "krikbuzz.ws.handoff-buffer-capacity=100000"})
@ActiveProfiles("test")
@Import(StalledPeerSpikeBase.TxBufferTuning.class)
class StalledPeerGraceIntegrationTest extends StalledPeerSpikeBase {
    private static final long GRACE = 500, STALL = 4000;

    private static WebSocketSession sessionOf(Subscriber s) throws Exception {
        Field sinkF = Subscriber.class.getDeclaredField("sink");
        sinkF.setAccessible(true);
        Object sink = sinkF.get(s);
        Field sessF = sink.getClass().getDeclaredField("session");
        sessF.setAccessible(true);
        return (WebSocketSession) sessF.get(sink);
    }

    @Test
    void theApplicationClosesAStalledSessionAfterTheGraceAndNeverInterruptsItsBlockedWriter() throws Exception {
        Blocked b = establish("C2-grace");
        assertNotNull(b, "could not saturate the socket buffers (see SPIKE output)");
        try {
            WebSocketSession session = sessionOf(b.sub());
            assertTrue(session.isOpen(), "session open while the writer is blocked");
            assertTrue(inTomcatSend(b.writer()));
            long sendStartedAround = b.blockedSinceNanos();      // within one 20 ms sample of the real start of the blocked send

            long failAt = System.nanoTime();
            b.sub().fail(FailureReason.SLOW_CONSUMER);
            // cleanup happens at once, independent of the stuck socket
            assertEquals(FailureReason.SLOW_CONSUMER, b.sub().failure());
            assertTrue(hub.subscribersOf(b.id()).isEmpty(), "unregistered immediately");
            assertFalse(hub.hasChannel(b.id()), "channel removed immediately");

            boolean interruptSeen = false;
            long closedMs = -1;
            while ((System.nanoTime() - failAt) / 1_000_000L < GRACE + 3000 && b.writer().isAlive()) {
                interruptSeen |= b.writer().isInterrupted();
                if (!session.isOpen()) { closedMs = (System.nanoTime() - failAt) / 1_000_000L; break; }
                sleepMs(5);
            }
            assertTrue(closedMs >= 0, "the application did not close the stalled session");
            boolean writerAliveAtClose = b.writer().isAlive();
            long msSinceSendStart = (System.nanoTime() - sendStartedAround) / 1_000_000L;
            say("C2-grace: sessionClosedAfterMs=%d (grace=%d) writerAliveAtClose=%s writerState=%s msSinceBlockedSendStart=%d (send timeout %d)",
                    closedMs, GRACE, writerAliveAtClose, b.writer().getState(), msSinceSendStart, STALL);
            assertTrue(closedMs >= GRACE - 100, "closed before the grace expired: " + closedMs);
            assertTrue(closedMs <= GRACE + 2000, "close not bounded by the grace: " + closedMs);

            // An interrupt (the pre-C2 behaviour) frees a blocked writer within ~60 ms (TF-94b-2). If the Tomcat send
            // timeout is still comfortably far away, the writer must therefore still be blocked well after the close.
            if (STALL - msSinceSendStart > 1200) {
                assertTrue(writerAliveAtClose, "writer freed by the time the session closed");
                sleepMs(300);
                interruptSeen |= b.writer().isInterrupted();
                assertTrue(b.writer().isAlive(), "writer was freed shortly after the close: it must have been interrupted");
            }

            long endWaitStart = System.nanoTime();
            boolean ended = b.writer().join(Duration.ofMillis(STALL + 4000));
            long endedAfterFailMs = (System.nanoTime() - failAt) / 1_000_000L;
            say("C2-grace: writerEnded=%s afterFailMs=%d (sessionClosedAfter=%d, tomcatSendTimeout=%d from send start) interruptFlagEverSeen=%s",
                    ended, endedAfterFailMs, closedMs, STALL, interruptSeen);
            assertTrue(ended, "blocked writer outlived the send timeout");
            assertFalse(interruptSeen, "the writer was interrupted");
            assertTrue(hub.subscribersOf(b.id()).isEmpty());
            assertDispatcherStillServesOthers(b.id());
        } finally { cleanup(b); }
    }
}
