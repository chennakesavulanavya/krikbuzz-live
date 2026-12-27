package live.krikbuzz.match;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import live.krikbuzz.auth.Role;
import live.krikbuzz.auth.User;
import live.krikbuzz.auth.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MatchControllerTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired MatchRepository matches;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper om;

    String matchId, adminToken, fanToken;
    static final String BALL = "{\"batter\":\"Rohit\",\"bowler\":\"Starc\",\"runsBat\":4}";

    @BeforeEach
    void setUp() throws Exception {
        String s = UUID.randomUUID().toString().substring(0, 8);
        matchId = "m-" + s;
        matches.save(new Match(matchId, "A", "B", 20));
        users.save(new User("adm" + s, "adm" + s + "@x.com", encoder.encode("password123"), Role.ADMIN));
        users.save(new User("fan" + s, "fan" + s + "@x.com", encoder.encode("password123"), Role.FAN));
        adminToken = login("adm" + s + "@x.com");
        fanToken = login("fan" + s + "@x.com");
    }

    private String login(String email) throws Exception {
        String r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"password123\"}")).andReturn().getResponse().getContentAsString();
        return om.readTree(r).get("token").asText();
    }

    @Test void recordingRequiresAdmin_anonymous401_fan403_admin201() throws Exception {
        mvc.perform(post("/api/matches/" + matchId + "/balls").contentType(MediaType.APPLICATION_JSON).content(BALL))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/matches/" + matchId + "/balls").header("Authorization", "Bearer " + fanToken)
                .contentType(MediaType.APPLICATION_JSON).content(BALL)).andExpect(status().isForbidden());
        mvc.perform(post("/api/matches/" + matchId + "/balls").header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON).content(BALL))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.seq").value(1)).andExpect(jsonPath("$.totalRuns").value(4));
    }

    @Test void fanAttemptLeavesNoBallBehind() throws Exception {
        mvc.perform(post("/api/matches/" + matchId + "/balls").header("Authorization", "Bearer " + fanToken)
                .contentType(MediaType.APPLICATION_JSON).content(BALL)).andExpect(status().isForbidden());
        mvc.perform(get("/api/matches/" + matchId + "/balls")).andExpect(jsonPath("$.balls.length()").value(0));
    }

    @Test void readEndpointsArePublicAndSinceFilters() throws Exception {
        for (int i = 0; i < 3; i++) mvc.perform(post("/api/matches/" + matchId + "/balls").header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON).content(BALL)).andExpect(status().isCreated());
        mvc.perform(get("/api/matches/" + matchId + "/balls?since=1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.balls.length()").value(2)).andExpect(jsonPath("$.balls[0].seq").value(2))
                .andExpect(jsonPath("$.balls[1].seq").value(3));
        mvc.perform(get("/api/matches/" + matchId + "/score")).andExpect(status().isOk())
                .andExpect(jsonPath("$.current.runs").value(12)).andExpect(jsonPath("$.current.overs").value("0.3"))
                .andExpect(jsonPath("$.current.runRate").value(24.0)).andExpect(jsonPath("$.lastSeq").value(3));
    }

    @Test void errorsMapToProperStatusCodes() throws Exception {
        mvc.perform(get("/api/matches/nope/balls")).andExpect(status().isNotFound());
        mvc.perform(get("/api/matches/" + matchId + "/balls?since=-1")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/matches/" + matchId + "/balls").header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"batter\":\"\",\"bowler\":\"x\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/matches/" + matchId + "/balls").header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"batter\":\"a\",\"bowler\":\"b\",\"runsBat\":2,\"extraType\":\"WIDE\",\"extraRuns\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test void demoMatchIsSeeded() throws Exception {
        mvc.perform(get("/api/matches/demo/score")).andExpect(status().isOk()).andExpect(jsonPath("$.matchId").value("demo"));
    }
}
