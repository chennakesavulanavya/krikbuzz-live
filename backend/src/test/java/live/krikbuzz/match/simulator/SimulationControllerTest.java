package live.krikbuzz.match.simulator;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import live.krikbuzz.auth.Role;
import live.krikbuzz.auth.User;
import live.krikbuzz.auth.UserRepository;
import live.krikbuzz.match.BallService;
import live.krikbuzz.match.Match;
import live.krikbuzz.match.MatchRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

// Own context (own properties): close it after the class so its connection pool is released. Cached contexts each hold a Hikari
// pool; on PostgreSQL (max_connections 100) too many cached pools starve later test classes ("too many clients already").
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SimulationControllerTest {
    static final String ALLOWED = "sc-" + UUID.randomUUID().toString().substring(0, 8);
    static final String NEVER_STARTED = "sn-" + UUID.randomUUID().toString().substring(0, 8);   // allow-listed, but no test ever starts it

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("krikbuzz.simulator.allowed-match-ids", () -> ALLOWED + "," + NEVER_STARTED);
        r.add("krikbuzz.simulator.interval-ms", () -> "3000");
    }

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired MatchRepository matches;
    @Autowired BallService balls;
    @Autowired MatchSimulator simulator;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper om;

    String adminToken, fanToken, notAllowed;
    final String url = "/api/matches/" + ALLOWED + "/simulate";

    @BeforeEach
    void setUp() throws Exception {
        if (!matches.existsById(ALLOWED)) matches.save(new Match(ALLOWED, "A", "B", 20));
        if (!matches.existsById(NEVER_STARTED)) matches.save(new Match(NEVER_STARTED, "A", "B", 20));
        String s = UUID.randomUUID().toString().substring(0, 8);
        notAllowed = "na-" + s;
        matches.save(new Match(notAllowed, "A", "B", 20));
        users.save(new User("adm" + s, "adm" + s + "@x.com", encoder.encode("password123"), Role.ADMIN));
        users.save(new User("fan" + s, "fan" + s + "@x.com", encoder.encode("password123"), Role.FAN));
        adminToken = login("adm" + s + "@x.com");
        fanToken = login("fan" + s + "@x.com");
    }

    @AfterEach void stopSimulator() { simulator.stop(ALLOWED); }

    private String login(String email) throws Exception {
        String r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"password123\"}")).andReturn().getResponse().getContentAsString();
        return om.readTree(r).get("token").asText();
    }

    private ResultActions postAs(String path, String token, String body) throws Exception {
        var b = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path);
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(body);
        return mvc.perform(b);
    }
    private ResultActions getAs(String path, String token) throws Exception {
        var b = get(path);
        if (token != null) b.header("Authorization", "Bearer " + token);
        return mvc.perform(b);
    }
    private JsonNode json(ResultActions r) throws Exception { return om.readTree(r.andReturn().getResponse().getContentAsString()); }

    @Test void anonymousIs401OnBothEndpointsAndNothingStarts() throws Exception {
        postAs(url, null, "{\"action\":\"start\"}").andExpect(status().isUnauthorized());
        postAs(url, null, null).andExpect(status().isUnauthorized());
        getAs(url, null).andExpect(status().isUnauthorized());
        assertFalse(simulator.status(ALLOWED).running());
    }

    @Test void aFanIs403OnBothEndpointsAndNothingStarts() throws Exception {
        long before = balls.score(ALLOWED).lastSeq();
        postAs(url, fanToken, "{\"action\":\"start\"}").andExpect(status().isForbidden());
        postAs(url, fanToken, null).andExpect(status().isForbidden());
        getAs(url, fanToken).andExpect(status().isForbidden());
        assertFalse(simulator.status(ALLOWED).running());
        assertEquals(before, balls.score(ALLOWED).lastSeq(), "a forbidden request writes nothing");
    }

    @Test void anAdminCanStartObserveAndStop() throws Exception {
        JsonNode start = json(postAs(url, adminToken, "{\"action\":\"start\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.running").value(true)).andExpect(jsonPath("$.matchId").value(ALLOWED))
                .andExpect(jsonPath("$.intervalMs").value(3000)));
        assertFalse(start.get("startedAt").isNull());
        getAs(url, adminToken).andExpect(status().isOk()).andExpect(jsonPath("$.running").value(true))
                .andExpect(jsonPath("$.startedAt").value(start.get("startedAt").asText()));
        JsonNode stop = json(postAs(url, adminToken, "{\"action\":\"stop\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.running").value(false)).andExpect(jsonPath("$.stoppedReason").value("STOPPED_BY_ADMIN")));
        assertEquals(start.get("startedAt"), stop.get("startedAt"));
        getAs(url, adminToken).andExpect(jsonPath("$.running").value(false));
    }

    @Test void startAndStopAreIdempotentAndAnEmptyBodyMeansStart() throws Exception {
        JsonNode a = json(postAs(url, adminToken, null).andExpect(status().isOk()).andExpect(jsonPath("$.running").value(true)));
        JsonNode b = json(postAs(url, adminToken, "{\"action\":\"start\"}").andExpect(status().isOk()).andExpect(jsonPath("$.running").value(true)));
        JsonNode c = json(postAs(url, adminToken, "{}").andExpect(status().isOk()).andExpect(jsonPath("$.running").value(true)));
        assertEquals(a.get("startedAt"), b.get("startedAt"), "repeated start returns the same job");
        assertEquals(a.get("startedAt"), c.get("startedAt"));
        postAs(url, adminToken, "{\"action\":\"stop\"}").andExpect(status().isOk()).andExpect(jsonPath("$.running").value(false));
        postAs(url, adminToken, "{\"action\":\"stop\"}").andExpect(status().isOk()).andExpect(jsonPath("$.running").value(false));
        postAs(url, adminToken, "").andExpect(status().isOk()).andExpect(jsonPath("$.running").value(true));
    }

    @Test void aMatchThatWasNeverStartedReportsNotRunning() throws Exception {
        String never = "/api/matches/" + NEVER_STARTED + "/simulate";
        getAs(never, adminToken).andExpect(status().isOk()).andExpect(jsonPath("$.running").value(false))
                .andExpect(jsonPath("$.ballsGenerated").value(0)).andExpect(jsonPath("$.startedAt").doesNotExist())
                .andExpect(jsonPath("$.stoppedReason").doesNotExist());
        postAs(never, adminToken, "{\"action\":\"stop\"}").andExpect(status().isOk()).andExpect(jsonPath("$.running").value(false));
        assertEquals(0, balls.score(NEVER_STARTED).lastSeq());
    }

    @Test void invalidActionsAndMalformedBodiesAre400WithTheUniformErrorBody() throws Exception {
        for (String body : new String[] {"{\"action\":\"pause\"}", "{\"action\":\"START\"}", "{\"action\":1}", "{\"action\":true}", "[]", "\"start\"", "{not json"}) {
            postAs(url, adminToken, body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").exists());
        }
        assertFalse(simulator.status(ALLOWED).running(), "a rejected request starts nothing");
    }

    @Test void anUnknownMatchIs404AndAnExistingMatchThatIsNotAllowListedIs400() throws Exception {
        String unknown = "/api/matches/does-not-exist/simulate";
        postAs(unknown, adminToken, "{\"action\":\"start\"}").andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
        getAs(unknown, adminToken).andExpect(status().isNotFound());
        postAs(unknown, adminToken, "{\"action\":\"stop\"}").andExpect(status().isNotFound());

        String other = "/api/matches/" + notAllowed + "/simulate";
        postAs(other, adminToken, "{\"action\":\"start\"}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").exists());
        postAs(other, adminToken, "{\"action\":\"stop\"}").andExpect(status().isBadRequest());
        getAs(other, adminToken).andExpect(status().isBadRequest());
        assertEquals(0, balls.score(notAllowed).lastSeq(), "no ball was written for a match that may not be simulated");
    }

    @Test void theDemoMatchIsNotAllowedWhenTheAllowListNamesAnotherMatch() throws Exception {
        postAs("/api/matches/demo/simulate", adminToken, "{\"action\":\"start\"}").andExpect(status().isBadRequest());
    }

    @Test void manualAdminRecordingStillWorksWhileTheSimulatorRuns() throws Exception {
        postAs(url, adminToken, "{\"action\":\"start\"}").andExpect(status().isOk());
        postAs("/api/matches/" + ALLOWED + "/balls", adminToken, "{\"batter\":\"Rohit\",\"bowler\":\"Starc\",\"runsBat\":4}")
                .andExpect(status().isCreated());
    }
}
