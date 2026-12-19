package dev.margin.thread;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.margin.AbstractApiIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class ThreadAndIdempotencyIntegrationTest extends AbstractApiIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void protectsPrivateThreadsPaginatesMessagesAndReplaysIdempotentWrites() throws Exception {
        String unique = UUID.randomUUID().toString();
        Account mentor = register("thread-mentor-" + unique + "@example.test", "Mentor");
        Account studentA = register("thread-student-a-" + unique + "@example.test", "Student A");
        Account studentB = register("thread-student-b-" + unique + "@example.test", "Student B");
        String repoId = createRepository(mentor, "thread-repo-" + unique);
        addMember(mentor, repoId, studentA.email(), "SUBMITTER");
        addMember(mentor, repoId, studentB.email(), "SUBMITTER");

        String createKey = "thread-create-" + UUID.randomUUID();
        MvcResult firstCreate = mockMvc.perform(post("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(studentA)).header("Idempotency-Key", createKey)
                        .contentType("application/json").content("{\"title\":\"Student A work\"}"))
                .andExpect(status().isCreated()).andReturn();
        JsonNode threadA = body(firstCreate);
        MvcResult createReplay = mockMvc.perform(post("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(studentA)).header("Idempotency-Key", createKey)
                        .contentType("application/json").content("{\"title\":\"Student A work\"}"))
                .andExpect(status().isCreated()).andExpect(header().string("Idempotency-Replayed", "true"))
                .andReturn();
        assertThat(body(createReplay).path("id").asText()).isEqualTo(threadA.path("id").asText());
        mockMvc.perform(post("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(studentA)).contentType("application/json")
                        .content("{\"title\":\"Duplicate thread\"}"))
                .andExpect(status().isConflict());
        JsonNode threadB = body(mockMvc.perform(post("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(studentB)).contentType("application/json")
                        .content("{\"title\":\"Student B work\"}"))
                .andExpect(status().isCreated()).andReturn());
        String threadAId = threadA.path("id").asText();
        String threadBId = threadB.path("id").asText();

        mockMvc.perform(get("/api/v1/threads/{threadId}", threadAId)
                        .header("Authorization", bearer(studentB)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/threads/{threadId}/messages", threadAId)
                        .header("Authorization", bearer(studentB)))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/threads/{threadId}/messages", threadAId)
                        .header("Authorization", bearer(studentB)).contentType("application/json")
                        .content("{\"body\":\"IDOR attempt\"}"))
                .andExpect(status().isNotFound());

        JsonNode mentorInbox = body(mockMvc.perform(get("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(mentor)))
                .andExpect(status().isOk()).andReturn());
        assertThat(mentorInbox.size()).isEqualTo(2);
        assertThat(mentorInbox.toString()).contains(studentA.email(), studentB.email());
        JsonNode studentInbox = body(mockMvc.perform(get("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(studentA)))
                .andExpect(status().isOk()).andReturn());
        assertThat(studentInbox.size()).isEqualTo(1);
        assertThat(studentInbox.get(0).path("id").asText()).isEqualTo(threadAId);

        String idempotencyKey = "thread-message-" + UUID.randomUUID();
        MvcResult firstPost = mockMvc.perform(post("/api/v1/threads/{threadId}/messages", threadAId)
                        .header("Authorization", bearer(studentA)).header("Idempotency-Key", idempotencyKey)
                        .contentType("application/json").content("{\"body\":\"Message 1\"}"))
                .andExpect(status().isCreated()).andReturn();
        String firstMessageId = body(firstPost).path("id").asText();
        MvcResult replay = mockMvc.perform(post("/api/v1/threads/{threadId}/messages", threadAId)
                        .header("Authorization", bearer(studentA)).header("Idempotency-Key", idempotencyKey)
                        .contentType("application/json").content("{\"body\":\"Message 1\"}"))
                .andExpect(status().isCreated()).andExpect(header().string("Idempotency-Replayed", "true"))
                .andReturn();
        assertThat(body(replay).path("id").asText()).isEqualTo(firstMessageId);

        mockMvc.perform(post("/api/v1/threads/{threadId}/messages", threadBId)
                        .header("Authorization", bearer(studentA)).header("Idempotency-Key", idempotencyKey)
                        .contentType("application/json").content("{\"body\":\"Different path\"}"))
                .andExpect(status().isConflict());

        for (int number = 2; number <= 5; number++) {
            mockMvc.perform(post("/api/v1/threads/{threadId}/messages", threadAId)
                            .header("Authorization", bearer(studentA)).contentType("application/json")
                            .content("{\"body\":\"Message " + number + "\"}"))
                    .andExpect(status().isCreated());
            Thread.sleep(3);
        }

        List<String> paginatedBodies = new ArrayList<>();
        String cursor = null;
        boolean hasMore;
        int pageCount = 0;
        do {
            String url = cursor == null
                    ? "/api/v1/threads/" + threadAId + "/messages?limit=2"
                    : "/api/v1/threads/" + threadAId + "/messages?limit=2&cursor=" + cursor;
            JsonNode page = body(mockMvc.perform(get(url).header("Authorization", bearer(studentA)))
                    .andExpect(status().isOk()).andReturn());
            for (JsonNode item : page.path("items")) {
                paginatedBodies.add(item.path("body").asText());
            }
            cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asText();
            hasMore = page.path("hasMore").asBoolean();
            pageCount++;
        } while (hasMore);

        assertThat(pageCount).isEqualTo(3);
        assertThat(paginatedBodies).containsExactly("Message 5", "Message 4", "Message 3", "Message 2", "Message 1");

        mockMvc.perform(patch("/api/v1/threads/{threadId}", threadAId)
                        .header("Authorization", bearer(mentor)).contentType("application/json")
                        .content("{\"status\":\"CHANGES_REQUESTED\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(patch("/api/v1/threads/{threadId}", threadAId)
                        .header("Authorization", bearer(studentA)).contentType("application/json")
                        .content("{\"status\":\"APPROVED\"}"))
                .andExpect(status().isForbidden());
    }

    private Account register(String email, String displayName) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"displayName\":\"" + displayName
                                + "\",\"password\":\"correct-horse-battery\"}"))
                .andExpect(status().isCreated()).andReturn();
        JsonNode json = body(result);
        return new Account(email, json.path("user").path("id").asText(), json.path("accessToken").asText());
    }

    private String createRepository(Account owner, String slug) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/repos")
                        .header("Authorization", bearer(owner)).contentType("application/json")
                        .content("{\"slug\":\"" + slug + "\",\"title\":\"Thread Test\","
                                + "\"taskPrompt\":\"Submit your work\"}"))
                .andExpect(status().isCreated()).andReturn();
        return body(result).path("id").asText();
    }

    private void addMember(Account owner, String repoId, String email, String role) throws Exception {
        mockMvc.perform(post("/api/v1/repos/{repoId}/members", repoId)
                        .header("Authorization", bearer(owner)).contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isOk());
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
