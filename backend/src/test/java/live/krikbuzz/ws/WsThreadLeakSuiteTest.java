package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.sun.management.HotSpotDiagnosticMXBean;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestClassOrder;

/**
 * Runs after every other test class (see junit-platform.properties). Every WebSocket lifecycle thread has a known name:
 * "ws-sub-*" (subscriber writer and replay threads), "ws-close-*" (closer threads) and "ws-dispatch-*" (match dispatchers).
 * Virtual threads are invisible to Thread.getAllStackTraces(), so the JDK thread dump (which includes them) is used.
 * Only those three prefixes are inspected; framework threads are ignored. A thread that is legitimately alive because a
 * client of a still-cached Spring context is connected would show up here too, which is exactly what must not exist
 * once the tests have cleaned up after themselves.
 */
@TestClassOrder(ClassOrderer.OrderAnnotation.class)
@Order(Integer.MAX_VALUE)
class WsThreadLeakSuiteTest {
    static final Set<String> PREFIXES = Set.of("ws-sub-", "ws-close-", "ws-dispatch-");

    static List<String> liveWsThreads() throws Exception {
        Path f = Files.createTempFile("threads", ".json");
        Files.delete(f);                                            // dumpThreads refuses an existing file
        try {
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                    .dumpThreads(f.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
            JsonNode root = new ObjectMapper().readTree(Files.readString(f));
            List<String> found = new ArrayList<>();
            for (JsonNode container : root.at("/threadDump/threadContainers")) {
                for (JsonNode t : container.path("threads")) {
                    String name = t.path("name").asText("");
                    if (PREFIXES.stream().anyMatch(name::startsWith)) found.add(name);
                }
            }
            return found;
        } finally { Files.deleteIfExists(f); }
    }

    @Test
    void noWebSocketWriterReplayCloserOrDispatcherThreadSurvivesTheSuite() throws Exception {
        java.util.concurrent.atomic.AtomicReference<List<String>> last = new java.util.concurrent.atomic.AtomicReference<>(List.of());
        boolean clean = Await.until(() -> {
            try { last.set(liveWsThreads()); } catch (Exception e) { throw new IllegalStateException(e); }
            return last.get().isEmpty();
        }, 15_000);
        assertTrue(clean, "leaked WebSocket lifecycle threads: " + last.get());
    }

    @Test
    void theDumpMechanismReallySeesVirtualAndPlatformWsThreads() throws Exception {
        java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
        Thread v = Thread.ofVirtual().name("ws-close-selfcheck").start(() -> { try { stop.await(); } catch (InterruptedException ignored) { } });
        Thread p = new Thread(() -> { try { stop.await(); } catch (InterruptedException ignored) { } }, "ws-dispatch-selfcheck");
        p.start();
        try {
            assertTrue(Await.until(() -> { try { return liveWsThreads().containsAll(List.of("ws-close-selfcheck", "ws-dispatch-selfcheck")); }
                                           catch (Exception e) { return false; } }, 5000),
                    "the detector must be able to see the threads it is meant to find");
        } finally {
            stop.countDown();
            v.join(); p.join();
        }
        assertTrue(Await.until(() -> { try { return !liveWsThreads().contains("ws-close-selfcheck"); } catch (Exception e) { return false; } }, 5000));
    }
}
