package dev.margin.thread;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.margin.api.ApiProblemException;
import dev.margin.db.RlsTransactionRunner;
import dev.margin.idempotency.IdempotencyService;
import dev.margin.repo.RepoRole;
import dev.margin.thread.ThreadDtos.BatchAiReviewRequest;
import dev.margin.thread.ThreadDtos.QueuedAiReviewResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Queues reviewer-authorized pre-reviews after committing their RLS-scoped state. */
@Service
public class ThreadAiReviewService {

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;
    private final IdempotencyService idempotencyService;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final String triageQueue;

    public ThreadAiReviewService(JdbcClient jdbcClient,
                                 RlsTransactionRunner rlsTransactionRunner,
                                 IdempotencyService idempotencyService,
                                 StringRedisTemplate redisTemplate,
                                 ObjectMapper objectMapper,
                                 @Value("${margin.redis.triage-queue:margin:triage:queue}") String triageQueue) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
        this.idempotencyService = idempotencyService;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.triageQueue = triageQueue;
    }

    public IdempotencyService.Result<QueuedAiReviewResponse> queueBatch(
            UUID userId, UUID repoId, BatchAiReviewRequest request,
            String idempotencyKey, String requestPath) {
        IdempotencyService.Result<QueuedAiReviewResponse> result = rlsTransactionRunner.runAsUser(userId, () ->
                idempotencyService.executeInCurrentTransaction(
                        userId, idempotencyKey, "POST", requestPath, 202,
                        QueuedAiReviewResponse.class, () -> prepareBatch(userId, repoId, request)));

        // Redis is deliberately touched only after the review rows and idempotency response commit.
        // A replay may add a duplicate queue item; the worker claims each review row idempotently.
        for (UUID threadId : result.body().threadIds()) {
            try {
                redisTemplate.opsForList().rightPush(
                        triageQueue, objectMapper.writeValueAsString(new TriageQueueMessage(repoId, threadId, userId)));
            } catch (DataAccessException exception) {
                throw ApiProblemException.serviceUnavailable("AI review jobs could not be queued. Please retry.");
            }
        }
        return result;
    }

    public IdempotencyService.Result<QueuedAiReviewResponse> queueThread(
            UUID userId, UUID threadId, String idempotencyKey, String requestPath) {
        UUID repoId = rlsTransactionRunner.runAsUser(userId, () -> {
            Optional<ThreadLocation> location = jdbcClient.sql("""
                            SELECT thread.repo_id, membership.role
                            FROM threads AS thread
                            JOIN repo_memberships AS membership
                              ON membership.repo_id = thread.repo_id AND membership.user_id = :userId
                            WHERE thread.id = :threadId
                            """)
                    .param("threadId", threadId)
                    .param("userId", userId)
                    .query((rs, rowNum) -> new ThreadLocation(
                            rs.getObject("repo_id", UUID.class),
                            RepoRole.valueOf(rs.getString("role"))))
                    .optional();
            ThreadLocation found = location.orElseThrow(() -> ApiProblemException.notFound("Thread not found."));
            if (found.role() == RepoRole.SUBMITTER) {
                throw ApiProblemException.forbidden("Only repository reviewers can request an AI pre-review.");
            }
            return found.repoId();
        });
        return queueBatch(userId, repoId, new BatchAiReviewRequest(List.of(threadId), false),
                idempotencyKey, requestPath);
    }

    private QueuedAiReviewResponse prepareBatch(UUID userId, UUID repoId, BatchAiReviewRequest request) {
        requireReviewer(repoId, userId);
        List<UUID> requestedIds = request == null ? null : request.threadIds();
        boolean onlyOpen = request == null || (request.onlyOpen() == null
                ? requestedIds == null : request.onlyOpen());
        if (requestedIds != null && requestedIds.isEmpty()) {
            return new QueuedAiReviewResponse(0, List.of());
        }

        var query = jdbcClient.sql("""
                        SELECT thread.id
                        FROM threads AS thread
                        WHERE thread.repo_id = :repoId
                          AND EXISTS (SELECT 1 FROM messages AS message
                                      WHERE message.thread_id = thread.id)
                        """ + (onlyOpen ? " AND thread.status = 'OPEN'" : "")
                + (requestedIds == null ? "" : " AND thread.id IN (:threadIds)")
                + " ORDER BY thread.id");
        query.param("repoId", repoId);
        if (requestedIds != null) {
            query.param("threadIds", requestedIds);
        }
        List<UUID> threadIds = query.query(UUID.class).list();
        for (UUID threadId : threadIds) {
            jdbcClient.sql("""
                            INSERT INTO thread_ai_reviews
                                (thread_id, repo_id, status, requested_by, error_message, updated_at)
                            VALUES (:threadId, :repoId, 'QUEUED', :requestedBy, NULL, now())
                            ON CONFLICT (thread_id) DO UPDATE
                            SET status = 'QUEUED', requested_by = EXCLUDED.requested_by,
                                error_message = NULL, updated_at = now()
                            """)
                    .param("threadId", threadId)
                    .param("repoId", repoId)
                    .param("requestedBy", userId)
                    .update();
        }
        return new QueuedAiReviewResponse(threadIds.size(), threadIds);
    }

    private void requireReviewer(UUID repoId, UUID userId) {
        RepoRole role = jdbcClient.sql("""
                        SELECT role FROM repo_memberships
                        WHERE repo_id = :repoId AND user_id = :userId
                        """)
                .param("repoId", repoId)
                .param("userId", userId)
                .query(String.class)
                .optional()
                .map(RepoRole::valueOf)
                .orElseThrow(() -> ApiProblemException.notFound("Repository not found."));
        if (role == RepoRole.SUBMITTER) {
            throw ApiProblemException.forbidden("Only repository reviewers can request AI pre-reviews.");
        }
    }

    private record ThreadLocation(UUID repoId, RepoRole role) { }
    private record TriageQueueMessage(UUID repoId, UUID threadId, UUID requestedBy) { }
}
