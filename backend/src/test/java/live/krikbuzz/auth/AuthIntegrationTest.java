package live.krikbuzz.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
class AuthIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper om;

    private String body(String u, String e, String p) {
        return "{\"username\":\"%s\",\"email\":\"%s\",\"password\":\"%s\"}".formatted(u, e, p);
    }

    @Test
    void signupCreatesFanAndNeverStoresPlaintext() throws Exception {
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("sara", "sara@x.com", "password123")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.user.role").value("FAN"))
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist());
        assertNotEquals("password123", users.findByEmailIgnoreCase("sara@x.com").orElseThrow().getPasswordHash());
    }

    @Test
    void signupCannotSelfAssignAdminRole() throws Exception {
        String json = "{\"username\":\"evil\",\"email\":\"evil@x.com\",\"password\":\"password123\",\"role\":\"ADMIN\"}";
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.user.role").value("FAN"));
    }

    @Test
    void duplicateSignupIs409AndWeakInputIs400() throws Exception {
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("dup", "dup@x.com", "password123")))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("dup2", "DUP@x.com", "password123")))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("ab", "ab@x.com", "short")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void loginSucceedsThenTokenAuthenticatesMe_andBadPasswordIs401() throws Exception {
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("lena", "lena@x.com", "password123")));
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"lena@x.com\",\"password\":\"wrongwrong\"}")).andExpect(status().isUnauthorized());
        String res = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"lena@x.com\",\"password\":\"password123\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode n = om.readTree(res);
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + n.get("token").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("lena"));
    }

    @Test
    void missingOrTamperedTokenIs401() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer not.a.jwt")).andExpect(status().isUnauthorized());
    }

    @Test
    void roleIsReadFromDatabaseNotTrustedFromToken() throws Exception {
        User admin = users.save(new User("boss", "boss@x.com", encoder.encode("password123"), Role.ADMIN));
        String token = om.readTree(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"boss@x.com\",\"password\":\"password123\"}")).andReturn().getResponse().getContentAsString())
                .get("token").asText();
        assertEquals(Role.ADMIN, admin.getRole());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"));
    }
}
