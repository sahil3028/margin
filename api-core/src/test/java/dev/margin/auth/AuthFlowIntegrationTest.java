package dev.margin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import dev.margin.AbstractApiIntegrationTest;
import dev.margin.db.RlsTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class AuthFlowIntegrationTest extends AbstractApiIntegrationTest {

    private static final String ORIGIN = "http://localhost:3000";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcClient jdbcClient;
    @Autowired private RlsTransactionRunner rlsTransactionRunner;

    @Test
    void registerLoginBearerRefreshRotationReuseAndLogout() throws Exception {
        String email = "auth-" + UUID.randomUUID() + "@example.test";
        String password = "correct-horse-battery";
        String registerBody = json("email", email, "displayName", "Auth User", "password", password);

        MvcResult registered = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json").content(registerBody))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Set-Cookie"))
                .andReturn();
        JsonNode registeredJson = body(registered);
        String userId = registeredJson.path("user").path("id").asString();
        String accessToken = registeredJson.path("accessToken").asString();
        String token1 = cookieValue(registered);
        assertThat(accessToken).isNotBlank();
        assertThat(registered.getResponse().getHeader("Set-Cookie")).contains("HttpOnly").contains("SameSite=Lax");
        assertThat(registeredJson.path("expiresInSeconds").asLong()).isEqualTo(900);

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json").content(registerBody))
                .andExpect(status().isConflict());

        MvcResult loggedIn = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(json("email", "  " + email.toUpperCase() + " ", "password", password)))
                .andExpect(status().isOk())
                .andExpect(header().exists("Set-Cookie"))
                .andReturn();
        assertThat(body(loggedIn).path("accessToken").asString()).isNotBlank();

        String invalidPasswordDetail = problemDetail(mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(json("email", email, "password", "wrong-password")))
                .andExpect(status().isUnauthorized()).andReturn());
        String unknownEmailDetail = problemDetail(mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(json("email", "missing-" + UUID.randomUUID() + "@example.test",
                                "password", "wrong-password")))
                .andExpect(status().isUnauthorized()).andReturn());
        assertThat(invalidPasswordDetail).isEqualTo("Invalid email or password.");
        assertThat(unknownEmailDetail).isEqualTo(invalidPasswordDetail);

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + accessToken + "tampered"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token1)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(403));
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", "null")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token1)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(403));
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", "https://attacker.example")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token1)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(403));
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", ORIGIN).header("Sec-Fetch-Site", "cross-site")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token1)))
                .andExpect(status().isForbidden());

        MvcResult rotated = mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", ORIGIN).cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token1)))
                .andExpect(status().isOk()).andExpect(header().exists("Set-Cookie")).andReturn();
        String token2 = cookieValue(rotated);
        assertThat(token2).isNotEqualTo(token1);

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", ORIGIN).cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token1)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));

        UUID userUuid = UUID.fromString(userId);
        String token1Hash = sha256(token1);
        UUID familyId = rlsTransactionRunner.runAsUser(userUuid, () -> jdbcClient.sql(
                        "SELECT family_id FROM refresh_tokens WHERE token_hash = :tokenHash")
                .param("tokenHash", token1Hash)
                .query(UUID.class).single());
        int activeInCompromisedFamily = rlsTransactionRunner.runAsUser(userUuid, () -> jdbcClient.sql(
                        "SELECT count(*) FROM refresh_tokens WHERE family_id = :familyId AND revoked_at IS NULL")
                .param("familyId", familyId)
                .query(Integer.class).single());
        assertThat(activeInCompromisedFamily).isZero();

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", ORIGIN).cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", token2)))
                .andExpect(status().isUnauthorized());

        String logoutEmail = "logout-" + UUID.randomUUID() + "@example.test";
        MvcResult logoutAccount = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(json("email", logoutEmail, "displayName", "Logout User", "password", password)))
                .andExpect(status().isCreated()).andReturn();
        String logoutToken = cookieValue(logoutAccount);
        mockMvc.perform(post("/api/v1/auth/logout")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", logoutToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", "https://attacker.example")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", logoutToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", ORIGIN).header("Sec-Fetch-Site", "cross-site")
                        .cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", logoutToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", ORIGIN).cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", logoutToken)))
                .andExpect(status().isNoContent())
                .andExpect(cookie().maxAge("margin_refresh_token", 0));
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", ORIGIN).cookie(new jakarta.servlet.http.Cookie("margin_refresh_token", logoutToken)))
                .andExpect(status().isUnauthorized());
    }

    private String json(String... keyValues) throws Exception {
        var node = objectMapper.createObjectNode();
        for (int index = 0; index < keyValues.length; index += 2) {
            node.put(keyValues[index], keyValues[index + 1]);
        }
        return objectMapper.writeValueAsString(node);
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String cookieValue(MvcResult result) {
        String header = result.getResponse().getHeader("Set-Cookie");
        assertThat(header).isNotNull();
        return header.substring("margin_refresh_token=".length(), header.indexOf(';'));
    }

    private String problemDetail(MvcResult result) throws Exception {
        return body(result).path("detail").asString();
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.US_ASCII)));
    }
}
