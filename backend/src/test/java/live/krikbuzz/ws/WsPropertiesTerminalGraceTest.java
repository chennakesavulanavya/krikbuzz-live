package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** C2: terminal-grace-ms validation and compatibility (Spring binding is covered in TerminalGraceBindingTest). */
class WsPropertiesTerminalGraceTest {
    private static WsProperties with(Integer stall, Integer grace) {
        return new WsProperties(null, List.of(), null, null, null, null, stall, grace);
    }

    @Test
    void defaultIs1000() {
        assertEquals(1000, WsProperties.defaults().terminalGraceMs());
        assertEquals(1000, with(null, null).terminalGraceMs());
    }

    @Test
    void sevenArgConstructorStillWorksAndGetsTheDefault() {
        WsProperties p = new WsProperties(1024, List.of("demo"), 200, 500, 1000, 1000, 5000);
        assertEquals(1000, p.terminalGraceMs());
    }

    @Test
    void zeroIsAllowedAndMeansLegacy() {
        assertEquals(0, with(5000, 0).terminalGraceMs());
        assertEquals(0, with(1, 0).terminalGraceMs());
    }

    @Test
    void negativeIsRejectedClearly() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> with(5000, -1));
        assertTrue(e.getMessage().contains("terminal-grace-ms"));
    }

    @Test
    void graceMustBeBelowTheStallTimeout() {
        assertThrows(IllegalStateException.class, () -> with(1000, 1000));
        assertThrows(IllegalStateException.class, () -> with(1000, 2000));
        assertEquals(999, with(1000, 999).terminalGraceMs());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> with(500, 600));
        assertTrue(e.getMessage().contains("send-stall-timeout-ms"));
    }
}
