package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** C2: the real Spring context binds krikbuzz.ws.terminal-grace-ms through the canonical record constructor. */
@SpringBootTest(properties = "krikbuzz.ws.terminal-grace-ms=321")
@ActiveProfiles("test")
class TerminalGraceOverrideBindingTest {
    @Autowired WsProperties props;

    @Test
    void bound() { assertEquals(321, props.terminalGraceMs()); }
}
