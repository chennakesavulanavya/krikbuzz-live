package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * TF-94b. What happens to a writer that is blocked in a send when (1) only the session is closed, (2) only the writer is
 * interrupted, (3) the subscriber is failed the way production does today (interrupt + asynchronous close). The send
 * timeout is set to 60 s so neither the application nor a Tomcat timeout can end the send inside the 10 s windows
 * (Tomcat's own default is also larger than the window). Measurements are printed; only invariants are asserted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "krikbuzz.ws.send-stall-timeout-ms=60000", "krikbuzz.ws.outbound-queue-capacity=100000",
        "krikbuzz.ws.handoff-buffer-capacity=100000"})
@ActiveProfiles("test")
@Import(StalledPeerSpikeBase.TxBufferTuning.class)
class StalledPeerCloseSpikeTest extends StalledPeerSpikeBase {
    private static final long WINDOW_MS = 10_000;

    private long awaitWriterEnd(Thread w, long ms) {
        long start = System.nanoTime();
        try { return w.join(Duration.ofMillis(ms)) ? (System.nanoTime() - start) / 1_000_000L : -1; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return -1; }
    }

    private void report(String label, Blocked b, long writerEndMs) {
        say("%s: writerTerminated=%s afterMs=%d writerState=%s failure=%s subscribersRegistered=%d channelPresent=%s",
                label, writerEndMs >= 0, writerEndMs, b.writer().getState(), b.sub().failure(),
                hub.subscribersOf(b.id()).size(), hub.hasChannel(b.id()));
    }

    @Test
    void tf94b_1_closingOnlyTheSession() throws Exception {
        say("TF-94b runtime Tomcat: %s ; send timeout 60000 ms", tomcatVersion());
        Blocked b = establish("TF-94b-1 (session.close only)");
        assertNotNull(b, "could not saturate the socket buffers (see SPIKE output)");
        try {
            AtomicLong closeMs = new AtomicLong(-1);
            long t0 = System.nanoTime();
            Thread closer = Thread.ofVirtual().start(() -> {
                b.sub().closeSink(FailureReason.SHUTDOWN);            // exactly what MatchHub's closer thread runs, without fail()
                closeMs.set((System.nanoTime() - t0) / 1_000_000L);
            });
            boolean returned = closer.join(Duration.ofMillis(WINDOW_MS));
            say("TF-94b-1: session.close() returned=%s afterMs=%d", returned, closeMs.get());
            long end = awaitWriterEnd(b.writer(), WINDOW_MS);
            report("TF-94b-1", b, end);
            say("TF-94b-1: client after resuming to read: %s", b.peer().drain(8_000));
            assertDispatcherStillServesOthers(b.id());
            closer.join(Duration.ofSeconds(5));
        } finally { cleanup(b); }
    }

    @Test
    void tf94b_2_interruptingOnlyTheWriter() throws Exception {
        Blocked b = establish("TF-94b-2 (writer interrupt only)");
        assertNotNull(b, "could not saturate the socket buffers (see SPIKE output)");
        try {
            long t0 = System.nanoTime();
            b.writer().interrupt();
            long end = awaitWriterEnd(b.writer(), WINDOW_MS);
            say("TF-94b-2: interrupt delivered; observed %d ms", (System.nanoTime() - t0) / 1_000_000L);
            report("TF-94b-2", b, end);
            say("TF-94b-2: client after resuming to read: %s", b.peer().drain(8_000));
            assertDispatcherStillServesOthers(b.id());
        } finally { cleanup(b); }
    }

    @Test
    void tf94b_3_failingTheSubscriberLikeProductionDoesToday() throws Exception {
        Blocked b = establish("TF-94b-3 (fail(): interrupt + async close)");
        assertNotNull(b, "could not saturate the socket buffers (see SPIKE output)");
        try {
            long t0 = System.nanoTime();
            b.sub().fail(FailureReason.SLOW_CONSUMER);                // unconditional interrupt, onFailure -> closer thread -> sink.close
            long end = awaitWriterEnd(b.writer(), WINDOW_MS);
            say("TF-94b-3: fail() issued; observed %d ms", (System.nanoTime() - t0) / 1_000_000L);
            report("TF-94b-3", b, end);
            say("TF-94b-3: client after resuming to read: %s", b.peer().drain(8_000));
            assertDispatcherStillServesOthers(b.id());
        } finally { cleanup(b); }
    }
}
