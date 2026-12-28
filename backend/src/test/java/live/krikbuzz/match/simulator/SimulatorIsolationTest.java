package live.krikbuzz.match.simulator;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Structural guarantees: the simulator reaches the database only through BallService.record() and has no WebSocket
 * dependency, so persistence and delivery stay in their existing, separate code paths.
 */
class SimulatorIsolationTest {
    private static final List<Class<?>> SIMULATOR = List.of(MatchSimulator.class, MatchSimulator.Job.class, DeliveryGenerator.class,
            SimulationController.class, ExecutorTickScheduler.class, TickPolicy.class, TickScheduler.class, SimulatorProperties.class,
            SimulationStatus.class);
    private static final List<String> FORBIDDEN_PREFIXES = List.of("live.krikbuzz.ws", "org.springframework.web.socket", "jakarta.websocket",
            "org.springframework.jdbc", "org.springframework.data", "jakarta.persistence", "javax.sql", "java.sql", "org.hibernate");

    private static void check(Class<?> declaring, Class<?> type, String where) {
        while (type.isArray()) type = type.getComponentType();
        String n = type.getName();
        for (String f : FORBIDDEN_PREFIXES) assertFalse(n.startsWith(f), declaring.getSimpleName() + " " + where + " uses forbidden type " + n);
        assertNotEquals("live.krikbuzz.match.BallRepository", n, declaring.getSimpleName() + " " + where);
        assertNotEquals("live.krikbuzz.match.MatchRepository", n, declaring.getSimpleName() + " " + where);
    }

    @Test void noSimulatorClassHasAWebSocketOrDirectPersistenceTypeInItsFieldsConstructorsOrMethods() {
        for (Class<?> c : SIMULATOR) {
            for (Field f : c.getDeclaredFields()) check(c, f.getType(), "field " + f.getName());
            for (Constructor<?> k : c.getDeclaredConstructors()) for (Class<?> p : k.getParameterTypes()) check(c, p, "constructor");
            for (Method m : c.getDeclaredMethods()) {
                check(c, m.getReturnType(), "method " + m.getName() + " return");
                for (Class<?> p : m.getParameterTypes()) check(c, p, "method " + m.getName());
            }
        }
    }

    @Test void theSimulatorsOnlyCollaboratorForPersistenceIsBallService() throws Exception {
        boolean found = false;
        for (Field f : MatchSimulator.class.getDeclaredFields()) if (f.getType() == live.krikbuzz.match.BallService.class) found = true;
        assertTrue(found);
    }

    @Test void theSourceFilesImportNothingFromTheWebSocketOrPersistenceLayers() throws IOException {
        Path dir = Path.of("src/main/java/live/krikbuzz/match/simulator");
        assertTrue(Files.isDirectory(dir), "run from the backend module directory: " + dir.toAbsolutePath());
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> java = files.filter(p -> p.toString().endsWith(".java")).toList();
            assertTrue(java.size() >= 8, "found " + java);
            for (Path p : java) {
                String src = Files.readString(p);
                for (String line : src.split("\n")) {
                    if (!line.startsWith("import ")) continue;
                    for (String bad : FORBIDDEN_PREFIXES) assertFalse(line.startsWith("import " + bad), p.getFileName() + ": " + line);
                    assertFalse(line.contains("BallRepository") || line.contains("MatchRepository"), p.getFileName() + ": " + line);
                }
                assertFalse(src.contains("JdbcTemplate") || src.contains("EntityManager") || src.contains("@Query"), p.getFileName() + " must not touch the database directly");
            }
        }
    }

    @Test void theSimulatorDoesNotAutostart() {
        for (Method m : MatchSimulator.class.getDeclaredMethods()) {
            assertFalse(m.isAnnotationPresent(org.springframework.context.event.EventListener.class), m.getName());
            assertFalse(m.isAnnotationPresent(org.springframework.scheduling.annotation.Scheduled.class), m.getName());
            assertFalse(m.isAnnotationPresent(jakarta.annotation.PostConstruct.class), m.getName());
        }
    }
}
