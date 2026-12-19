package dev.margin.repo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import dev.margin.AbstractApiIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class RepoRbacIntegrationTest extends AbstractApiIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void enforcesRepositoryRolePermissionsAndPrivateConstraintsProjection() throws Exception {
        String unique = UUID.randomUUID().toString();
        Account owner = register("owner-" + unique + "@example.test", "Owner");
        Account reviewer = register("reviewer-" + unique + "@example.test", "Co Mentor");
        Account student = register("student-" + unique + "@example.test", "Student");
        Account outsider = register("outsider-" + unique + "@example.test", "Outsider");

        MvcResult created = mockMvc.perform(post("/api/v1/repos")
                        .header("Authorization", bearer(owner))
                        .contentType("application/json")
                        .content("""
                                {"slug":"private-review","title":"Private review","description":"Algebra",
                                 "taskPrompt":"Show your reasoning","constraintsMarkdown":"Secret grading rubric...",
                                 "studentAiMode":"SOCRATIC_HINTS"}
                                """))
                .andExpect(status().isCreated()).andReturn();
        JsonNode repository = body(created);
        String repositoryId = repository.path("id").asText();
        assertThat(repository.path("role").asText()).isEqualTo("OWNER");

        addMember(owner, repositoryId, student.email(), "SUBMITTER").andExpect(status().isOk());
        addMember(owner, repositoryId, reviewer.email(), "REVIEWER").andExpect(status().isOk());

        JsonNode studentView = body(mockMvc.perform(get("/api/v1/repos/{repositoryId}", repositoryId)
                        .header("Authorization", bearer(student)))
                .andExpect(status().isOk()).andReturn());
        assertThat(studentView.path("taskPrompt").asText()).isEqualTo("Show your reasoning");
        assertThat(studentView.path("constraintsMarkdown").isNull()).isTrue();

        JsonNode studentListItem = body(mockMvc.perform(get("/api/v1/repos")
                        .header("Authorization", bearer(student)))
                .andExpect(status().isOk()).andReturn()).get(0);
        assertThat(studentListItem.path("constraintsMarkdown").isNull()).isTrue();

        for (Account reviewerOrOwner : new Account[]{owner, reviewer}) {
            JsonNode reviewerView = body(mockMvc.perform(get("/api/v1/repos/{repositoryId}", repositoryId)
                            .header("Authorization", bearer(reviewerOrOwner)))
                    .andExpect(status().isOk()).andReturn());
            assertThat(reviewerView.path("constraintsMarkdown").asText()).isEqualTo("Secret grading rubric...");
        }

        JsonNode members = body(mockMvc.perform(get("/api/v1/repos/{repositoryId}/members", repositoryId)
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isOk()).andReturn());
        assertThat(members.size()).isEqualTo(3);
        assertThat(members.toString()).contains("SUBMITTER").contains("REVIEWER").contains("OWNER");

        mockMvc.perform(patch("/api/v1/repos/{repositoryId}", repositoryId)
                        .header("Authorization", bearer(student)).contentType("application/json")
                        .content("{\"title\":\"attacker update\"}"))
                .andExpect(status().isForbidden());
        addMember(student, repositoryId, outsider.email(), "SUBMITTER")
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/repos/{repositoryId}", repositoryId)
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/repos/{repositoryId}", repositoryId)
                        .header("Authorization", bearer(outsider)))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/v1/repos/{repositoryId}", repositoryId)
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isNoContent());
    }

    private org.springframework.test.web.servlet.ResultActions addMember(Account actor, String repositoryId,
                                                                           String email, String role)
            throws Exception {
        return mockMvc.perform(post("/api/v1/repos/{repositoryId}/members", repositoryId)
                .header("Authorization", bearer(actor))
                .contentType("application/json")
                .content("{\"email\":\"" + email + "\",\"role\":\"" + role + "\"}"));
    }

    private Account register(String email, String displayName) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", "http://localhost:3000")
                        .contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"displayName\":\"" + displayName
                                + "\",\"password\":\"correct-horse-battery\"}"))
                .andExpect(status().isCreated()).andReturn();
        JsonNode json = body(result);
        return new Account(email, json.path("user").path("id").asText(),
                json.path("accessToken").asText());
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static String bearer(Account account) {
        return "Bearer " + account.accessToken();
    }

    private record Account(String email, String id, String accessToken) {
    }
}
