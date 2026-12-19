package dev.margin.thread;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import dev.margin.AbstractApiIntegrationTest;
import dev.margin.db.RlsTransactionRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class ThreadAiReviewIntegrationTest extends AbstractApiIntegrationTest {

    private static final String TRIAGE_QUEUE = "margin:triage:queue";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private RlsTransactionRunner rlsTransactionRunner;
    @Autowired private JdbcClient jdbcClient;

    @AfterEach
    void clearTriageQueue() {
        redisTemplate.delete(TRIAGE_QUEUE);
    }

    @Test
    void queuesMentorReviewsAndKeepsReviewDataHiddenFromSubmitters() throws Exception {
        redisTemplate.delete(TRIAGE_QUEUE);
        String suffix = UUID.randomUUID().toString();
        Account mentor = register("triage-mentor-" + suffix + "@example.test", "Triage Mentor");
        Account student = register("triage-student-" + suffix + "@example.test", "Triage Student");
        String repoId = createRepository(mentor, "triage-repo-" + suffix.replace('-', 'a'));
        addMember(mentor, repoId, student.email(), "SUBMITTER");
        JsonNode thread = body(mockMvc.perform(post("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(student)).contentType("application/json")
                        .content("{\"title\":\"Review this answer\",\"initialMessage\":\"My evidence-based answer.\"}"))
                .andExpect(status().isCreated()).andReturn());
        String threadId = thread.path("id").asText();

        JsonNode queued = body(mockMvc.perform(post("/api/v1/repos/{repoId}/threads/ai-review-all", repoId)
                        .header("Authorization", bearer(mentor)).header("Idempotency-Key", "triage-" + suffix)
                        .contentType("application/json").content("{}"))
                .andExpect(status().isAccepted()).andReturn());
        assertThat(queued.path("queuedCount").asInt()).isEqualTo(1);
        assertThat(queued.path("threadIds").get(0).asText()).isEqualTo(threadId);
        mockMvc.perform(post("/api/v1/repos/{repoId}/threads/ai-review-all", repoId)
                        .header("Authorization", bearer(mentor)).header("Idempotency-Key", "triage-" + suffix)
                        .contentType("application/json").content("{}"))
                .andExpect(status().isAccepted()).andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                                .string("Idempotency-Replayed", "true"));
        String jobJson = redisTemplate.opsForList().leftPop(TRIAGE_QUEUE);
        assertThat(jobJson).isNotNull();
        JsonNode job = objectMapper.readTree(jobJson);
        assertThat(job.path("repoId").asText()).isEqualTo(repoId);
        assertThat(job.path("threadId").asText()).isEqualTo(threadId);
        assertThat(job.path("requestedBy").asText()).isEqualTo(mentor.userId());

        JsonNode mentorThreads = body(mockMvc.perform(get("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(mentor)))
                .andExpect(status().isOk()).andReturn());
        assertThat(mentorThreads.get(0).path("aiReview").path("status").asText()).isEqualTo("QUEUED");

        mockMvc.perform(post("/api/v1/repos/{repoId}/threads/ai-review-all", repoId)
                        .header("Authorization", bearer(student)).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());

        rlsTransactionRunner.runAsUser(UUID.fromString(mentor.userId()), () -> {
            jdbcClient.sql("""
                            UPDATE thread_ai_reviews
                            SET status = 'READY', verdict = 'WRONG', short_note = 'Private mentor note.',
                                sources_json = '[{"filename":"rubric.pdf","pageNumber":4,"visibility":"RUBRIC"}]'::jsonb,
                                updated_at = now()
                            WHERE thread_id = :threadId
                            """)
                    .param("threadId", UUID.fromString(threadId))
                    .update();
            return null;
        });

        JsonNode studentDetail = body(mockMvc.perform(get("/api/v1/threads/{threadId}", threadId)
                        .header("Authorization", bearer(student)))
                .andExpect(status().isOk()).andReturn());
        assertThat(studentDetail.path("aiReview").isNull()).isTrue();
        JsonNode studentThreads = body(mockMvc.perform(get("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(student)))
                .andExpect(status().isOk()).andReturn());
        assertThat(studentThreads.get(0).path("aiReview").isNull()).isTrue();
        assertThat(studentThreads.toString()).doesNotContain("Private mentor note.", "rubric.pdf");

        long visibleReviewRows = rlsTransactionRunner.runAsUser(UUID.fromString(student.userId()), () ->
                jdbcClient.sql("SELECT count(*) FROM thread_ai_reviews WHERE thread_id = :threadId")
                        .param("threadId", UUID.fromString(threadId))
                        .query(Long.class)
                        .single());
        assertThat(visibleReviewRows).isZero();

        JsonNode mentorDetail = body(mockMvc.perform(get("/api/v1/threads/{threadId}", threadId)
                        .header("Authorization", bearer(mentor)))
                .andExpect(status().isOk()).andReturn());
        assertThat(mentorDetail.path("aiReview").path("verdict").asText()).isEqualTo("WRONG");
        assertThat(mentorDetail.path("aiReview").path("shortNote").asText()).isEqualTo("Private mentor note.");
        assertThat(mentorDetail.path("aiReview").path("sources").get(0).path("visibility").asText())
                .isEqualTo("RUBRIC");
    }

    private Account register(String email, String displayName) throws Exception {
        JsonNode json = body(mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"displayName\":\"" + displayName
                                + "\",\"password\":\"correct-horse-battery\"}"))
                .andExpect(status().isCreated()).andReturn());
        return new Account(email, json.path("user").path("id").asText(), json.path("accessToken").asText());
    }

    private String createRepository(Account owner, String slug) throws Exception {
        return body(mockMvc.perform(post("/api/v1/repos")
                        .header("Authorization", bearer(owner)).contentType("application/json")
                        .content("{\"slug\":\"" + slug + "\",\"title\":\"Triage Test\","
                                + "\"taskPrompt\":\"Submit a reasoned answer.\"}"))
                .andExpect(status().isCreated()).andReturn()).path("id").asText();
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

    private record Account(String email, String userId, String accessToken) { }
}
