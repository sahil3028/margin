package dev.margin.thread;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import dev.margin.api.ApiProblemException;
import dev.margin.db.RlsTransactionRunner;
import dev.margin.idempotency.IdempotencyService;
import dev.margin.repo.RepoRole;
import dev.margin.thread.ThreadDtos.AttachmentSummary;
import dev.margin.thread.ThreadDtos.CreateMessageRequest;
import dev.margin.thread.ThreadDtos.CreateThreadRequest;
import dev.margin.thread.ThreadDtos.MessagePage;
import dev.margin.thread.ThreadDtos.MessageResponse;
import dev.margin.thread.ThreadDtos.PatchThreadRequest;
import dev.margin.thread.ThreadDtos.ThreadResponse;
import dev.margin.thread.ThreadDtos.ThreadSummary;
import dev.margin.thread.ThreadDtos.ThreadAiReview;
import dev.margin.thread.ThreadDtos.ThreadAiReviewSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
public class ThreadService {

    private static final TypeReference<List<AttachmentSummary>> ATTACHMENT_LIST = new TypeReference<>() { };
    private static final TypeReference<List<ThreadAiReviewSource>> AI_REVIEW_SOURCE_LIST = new TypeReference<>() { };

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;
    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    public ThreadService(JdbcClient jdbcClient, RlsTransactionRunner rlsTransactionRunner,
                         IdempotencyService idempotencyService, ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
        this.idempotencyService = idempotencyService;
        this.objectMapper = objectMapper;
    }

    public IdempotencyService.Result<ThreadResponse> create(UUID userId, UUID repoId,
                                                              CreateThreadRequest request,
                                                              String idempotencyKey, String requestPath) {
        try {
            return idempotencyService.execute(userId, idempotencyKey, "POST", requestPath,
                    201, ThreadResponse.class, () -> createInTransaction(userId, repoId, request));
        } catch (DataIntegrityViolationException exception) {
            throw ApiProblemException.conflict("A submission thread already exists for this repository and student.");
        }
    }

    public List<ThreadSummary> list(UUID userId, UUID repoId) {
        return rlsTransactionRunner.runAsUser(userId, () -> {
            requireRepoMember(repoId, userId);
            return jdbcClient.sql("""
                            SELECT thread.id, thread.repo_id, thread.student_id,
                                   student.display_name AS student_display_name,
                                   student.email AS student_email, thread.title, thread.status,
                                   thread.last_message_at, count(message.id) AS message_count,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.status END
                                       AS ai_review_status,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.verdict END
                                       AS ai_review_verdict,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.short_note END
                                       AS ai_review_short_note,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.sources_json::text END
                                       AS ai_review_sources,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.updated_at END
                                       AS ai_review_updated_at,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.error_message END
                                       AS ai_review_error,
                                   CASE WHEN caller.role IN ('OWNER', 'REVIEWER') AND review.thread_id IS NOT NULL
                                       THEN CASE
                                           WHEN review.reviewed_message_id IS NULL THEN latest_message.id IS NOT NULL
                                           WHEN latest_message.id IS NULL THEN false
                                           WHEN reviewed_message.id IS NULL THEN true
                                           ELSE (latest_message.created_at, latest_message.id)
                                                > (reviewed_message.created_at, reviewed_message.id)
                                       END
                                       ELSE NULL
                                   END AS ai_review_is_stale
                            FROM threads AS thread
                            JOIN users AS student ON student.id = thread.student_id
                            JOIN repo_memberships AS caller
                              ON caller.repo_id = thread.repo_id AND caller.user_id = :userId
                            LEFT JOIN messages AS message ON message.thread_id = thread.id
                            LEFT JOIN thread_ai_reviews AS review ON review.thread_id = thread.id
                            LEFT JOIN messages AS reviewed_message
                              ON reviewed_message.id = review.reviewed_message_id
                            LEFT JOIN LATERAL (
                                SELECT recent.id, recent.created_at
                                FROM messages AS recent
                                WHERE recent.thread_id = thread.id
                                ORDER BY recent.created_at DESC, recent.id DESC
                                LIMIT 1
                            ) AS latest_message ON true
                            WHERE thread.repo_id = :repoId
                            GROUP BY thread.id, student.display_name, student.email
                                   , caller.role, review.thread_id, review.status, review.verdict,
                                     review.short_note, review.sources_json, review.updated_at,
                                     review.error_message, review.reviewed_message_id,
                                     reviewed_message.id, reviewed_message.created_at,
                                     latest_message.id, latest_message.created_at
                            ORDER BY thread.last_message_at DESC, thread.id DESC
                            """)
                    .param("repoId", repoId)
                    .param("userId", userId)
                    .query((rs, rowNum) -> {
                        return new ThreadSummary(
                                rs.getObject("id", UUID.class),
                                rs.getObject("repo_id", UUID.class),
                                rs.getObject("student_id", UUID.class),
                                rs.getString("student_display_name"),
                                rs.getString("student_email"),
                                rs.getString("title"),
                                ThreadStatus.valueOf(rs.getString("status")),
                                instant(rs, "last_message_at"),
                                rs.getLong("message_count"),
                                aiReview(rs));
                    })
                    .list();
        });
    }

    public ThreadResponse get(UUID userId, UUID threadId) {
        return rlsTransactionRunner.runAsUser(userId, () -> requireThread(threadId));
    }

    public ThreadResponse patch(UUID userId, UUID threadId, PatchThreadRequest request) {
        return rlsTransactionRunner.runAsUser(userId, () -> {
            ThreadResponse thread = requireThread(threadId);
            RepoRole role = membershipRole(thread.repoId(), userId)
                    .orElseThrow(() -> ApiProblemException.notFound("Thread not found."));
            if (role != RepoRole.OWNER && role != RepoRole.REVIEWER) {
                throw ApiProblemException.forbidden("Only repository reviewers can change thread status.");
            }
            jdbcClient.sql("UPDATE threads SET status = :status, updated_at = now() WHERE id = :threadId")
                    .param("status", request.status().name())
                    .param("threadId", threadId)
                    .update();
            return requireThread(threadId);
        });
    }

    public MessagePage messages(UUID userId, UUID threadId, String rawCursor, int requestedLimit) {
        return rlsTransactionRunner.runAsUser(userId, () -> {
            requireThread(threadId);
            Cursor cursor = parseCursor(rawCursor);
            int limit = Math.clamp(requestedLimit, 1, 100);
            List<MessageRow> rows = loadMessageRows(threadId, cursor, limit + 1);
            boolean hasMore = rows.size() > limit;
            List<MessageRow> page = hasMore ? rows.subList(0, limit) : rows;
            List<MessageResponse> items = page.stream().map(this::toMessageResponse).toList();
            String nextCursor = hasMore && !page.isEmpty()
                    ? encodeCursor(page.getLast().createdAt(), page.getLast().id())
                    : null;
            return new MessagePage(items, nextCursor, hasMore);
        });
    }

    public IdempotencyService.Result<MessageResponse> postMessage(UUID userId, UUID threadId,
                                                                   CreateMessageRequest request,
                                                                   String idempotencyKey,
                                                                   String requestPath) {
        return idempotencyService.execute(userId, idempotencyKey, "POST", requestPath,
                201, MessageResponse.class, () -> postMessageInTransaction(userId, threadId, request));
    }

    private ThreadResponse createInTransaction(UUID userId, UUID repoId, CreateThreadRequest request) {
        requireRepoMember(repoId, userId);
        List<UUID> attachmentIds = normalizeIds(request.attachmentIds());
        if (!attachmentIds.isEmpty()) {
            requireReadyUnassignedAttachments(repoId, userId, attachmentIds);
        }

        UUID threadId = jdbcClient.sql("""
                        INSERT INTO threads (repo_id, student_id, title)
                        VALUES (:repoId, :studentId, :title)
                        RETURNING id
                        """)
                .param("repoId", repoId)
                .param("studentId", userId)
                .param("title", request.title().strip())
                .query(UUID.class)
                .single();

        UUID initialMessageId = null;
        if (request.initialMessage() != null) {
            if (request.initialMessage().isBlank()) {
                throw ApiProblemException.badRequest("initialMessage must be non-blank when provided.");
            }
            initialMessageId = insertUserMessage(threadId, userId, request.initialMessage().strip());
        }
        if (!attachmentIds.isEmpty()) {
            linkThreadAttachments(threadId, initialMessageId, userId, attachmentIds);
        }
        return requireThread(threadId);
    }

    private MessageResponse postMessageInTransaction(UUID userId, UUID threadId, CreateMessageRequest request) {
        ThreadResponse thread = requireThread(threadId);
        if (thread.status() == ThreadStatus.CLOSED) {
            throw ApiProblemException.conflict("Closed threads cannot receive messages.");
        }

        List<UUID> attachmentIds = normalizeIds(request.attachmentIds());
        if (!attachmentIds.isEmpty()) {
            requireReadyThreadAttachments(threadId, userId, attachmentIds);
        }

        UUID messageId = insertUserMessage(threadId, userId, request.body().strip());
        if (!attachmentIds.isEmpty()) {
            jdbcClient.sql("""
                            UPDATE attachments
                            SET message_id = :messageId
                            WHERE id IN (:attachmentIds)
                              AND thread_id = :threadId
                              AND uploaded_by = :userId
                              AND status = 'READY'
                              AND message_id IS NULL
                            """)
                    .param("messageId", messageId)
                    .param("attachmentIds", attachmentIds)
                    .param("threadId", threadId)
                    .param("userId", userId)
                    .update();
        }
        jdbcClient.sql("UPDATE threads SET last_message_at = now(), updated_at = now() WHERE id = :threadId")
                .param("threadId", threadId)
                .update();
        return loadMessage(messageId);
    }

    private UUID insertUserMessage(UUID threadId, UUID userId, String body) {
        return jdbcClient.sql("""
                        INSERT INTO messages (thread_id, sender_id, sender_type, body)
                        VALUES (:threadId, :senderId, 'USER', :body)
                        RETURNING id
                        """)
                .param("threadId", threadId)
                .param("senderId", userId)
                .param("body", body)
                .query(UUID.class)
                .single();
    }

    private void requireReadyUnassignedAttachments(UUID repoId, UUID userId, List<UUID> attachmentIds) {
        List<UUID> valid = jdbcClient.sql("""
                        SELECT id FROM attachments
                        WHERE id IN (:attachmentIds)
                          AND repo_id = :repoId
                          AND uploaded_by = :userId
                          AND status = 'READY'
                          AND thread_id IS NULL
                          AND message_id IS NULL
                        FOR UPDATE
                        """)
                .param("attachmentIds", attachmentIds)
                .param("repoId", repoId)
                .param("userId", userId)
                .query(UUID.class)
                .list();
        requireExactAttachmentSet(attachmentIds, valid);
    }

    private void requireReadyThreadAttachments(UUID threadId, UUID userId, List<UUID> attachmentIds) {
        List<UUID> valid = jdbcClient.sql("""
                        SELECT id FROM attachments
                        WHERE id IN (:attachmentIds)
                          AND thread_id = :threadId
                          AND uploaded_by = :userId
                          AND status = 'READY'
                          AND message_id IS NULL
                        FOR UPDATE
                        """)
                .param("attachmentIds", attachmentIds)
                .param("threadId", threadId)
                .param("userId", userId)
                .query(UUID.class)
                .list();
        requireExactAttachmentSet(attachmentIds, valid);
    }

    private static void requireExactAttachmentSet(List<UUID> requested, List<UUID> valid) {
        if (requested.size() != valid.size()) {
            throw ApiProblemException.badRequest(
                    "Every attachment must be READY, uploaded by you, and unlinked.");
        }
    }

    private void linkThreadAttachments(UUID threadId, UUID messageId, UUID userId, List<UUID> attachmentIds) {
        jdbcClient.sql("""
                        UPDATE attachments
                        SET thread_id = :threadId, message_id = :messageId
                        WHERE id IN (:attachmentIds)
                          AND uploaded_by = :userId
                          AND status = 'READY'
                          AND thread_id IS NULL
                          AND message_id IS NULL
                        """)
                .param("threadId", threadId)
                .param("messageId", messageId)
                .param("attachmentIds", attachmentIds)
                .param("userId", userId)
                .update();
    }

    private void requireRepoMember(UUID repoId, UUID userId) {
        if (membershipRole(repoId, userId).isEmpty()) {
            throw ApiProblemException.notFound("Repository not found.");
        }
    }

    private Optional<RepoRole> membershipRole(UUID repoId, UUID userId) {
        return jdbcClient.sql("SELECT role FROM repo_memberships WHERE repo_id = :repoId AND user_id = :userId")
                .param("repoId", repoId)
                .param("userId", userId)
                .query(String.class)
                .optional()
                .map(RepoRole::valueOf);
    }

    private ThreadResponse requireThread(UUID threadId) {
        return jdbcClient.sql("""
                        SELECT thread.id, thread.repo_id, thread.student_id,
                               student.display_name AS student_display_name,
                               student.email AS student_email, thread.title, thread.status,
                               thread.last_message_at, thread.created_at, thread.updated_at,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.status END
                                   AS ai_review_status,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.verdict END
                                   AS ai_review_verdict,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.short_note END
                                   AS ai_review_short_note,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.sources_json::text END
                                   AS ai_review_sources,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.updated_at END
                                   AS ai_review_updated_at,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') THEN review.error_message END
                                   AS ai_review_error,
                               CASE WHEN caller.role IN ('OWNER', 'REVIEWER') AND review.thread_id IS NOT NULL
                                   THEN CASE
                                       WHEN review.reviewed_message_id IS NULL THEN latest_message.id IS NOT NULL
                                       WHEN latest_message.id IS NULL THEN false
                                       WHEN reviewed_message.id IS NULL THEN true
                                       ELSE (latest_message.created_at, latest_message.id)
                                            > (reviewed_message.created_at, reviewed_message.id)
                                   END
                                   ELSE NULL
                               END AS ai_review_is_stale
                        FROM threads AS thread
                        JOIN users AS student ON student.id = thread.student_id
                        JOIN repo_memberships AS caller
                          ON caller.repo_id = thread.repo_id AND caller.user_id = app_current_user_id()
                        LEFT JOIN thread_ai_reviews AS review ON review.thread_id = thread.id
                        LEFT JOIN messages AS reviewed_message
                          ON reviewed_message.id = review.reviewed_message_id
                        LEFT JOIN LATERAL (
                            SELECT recent.id, recent.created_at
                            FROM messages AS recent
                            WHERE recent.thread_id = thread.id
                            ORDER BY recent.created_at DESC, recent.id DESC
                            LIMIT 1
                        ) AS latest_message ON true
                        WHERE thread.id = :threadId
                        """)
                .param("threadId", threadId)
                .query((rs, rowNum) -> mapThread(rs))
                .optional()
                .orElseThrow(() -> ApiProblemException.notFound("Thread not found."));
    }

    private List<MessageRow> loadMessageRows(UUID threadId, Cursor cursor, int limit) {
        String cursorClause = cursor == null ? "" : "AND (message.created_at, message.id) < (:cursorAt, :cursorId)";
        var query = jdbcClient.sql("""
                        SELECT message.id, message.thread_id, message.sender_id,
                               sender.display_name AS sender_display_name,
                               message.sender_type, message.body, message.created_at,
                               COALESCE((
                                   SELECT jsonb_agg(jsonb_build_object(
                                       'id', attachment.id,
                                       'originalFilename', attachment.original_filename,
                                       'contentType', attachment.content_type,
                                       'byteSize', attachment.byte_size,
                                       'status', attachment.status
                                   ) ORDER BY attachment.created_at, attachment.id)
                                   FROM attachments AS attachment
                                   WHERE attachment.message_id = message.id
                               ), '[]'::jsonb)::text AS attachments_json
                        FROM messages AS message
                        LEFT JOIN users AS sender ON sender.id = message.sender_id
                        WHERE message.thread_id = :threadId
                        """ + cursorClause + " ORDER BY message.created_at DESC, message.id DESC LIMIT :limit")
                .param("threadId", threadId)
                .param("limit", limit);
        if (cursor != null) {
            query.param("cursorAt", OffsetDateTime.ofInstant(cursor.createdAt(), ZoneOffset.UTC))
                    .param("cursorId", cursor.id());
        }
        return query.query((rs, rowNum) -> new MessageRow(
                rs.getObject("id", UUID.class),
                rs.getObject("thread_id", UUID.class),
                rs.getObject("sender_id", UUID.class),
                rs.getString("sender_display_name"),
                rs.getString("sender_type"),
                rs.getString("body"),
                instant(rs, "created_at"),
                rs.getString("attachments_json")))
                .list();
    }

    private MessageResponse loadMessage(UUID messageId) {
        return loadMessageRowsForId(messageId).orElseThrow(() -> ApiProblemException.notFound("Message not found."));
    }

    private Optional<MessageResponse> loadMessageRowsForId(UUID messageId) {
        Optional<MessageRow> row = jdbcClient.sql("""
                        SELECT message.id, message.thread_id, message.sender_id,
                               sender.display_name AS sender_display_name,
                               message.sender_type, message.body, message.created_at,
                               COALESCE((
                                   SELECT jsonb_agg(jsonb_build_object(
                                       'id', attachment.id,
                                       'originalFilename', attachment.original_filename,
                                       'contentType', attachment.content_type,
                                       'byteSize', attachment.byte_size,
                                       'status', attachment.status
                                   ) ORDER BY attachment.created_at, attachment.id)
                                   FROM attachments AS attachment
                                   WHERE attachment.message_id = message.id
                               ), '[]'::jsonb)::text AS attachments_json
                        FROM messages AS message
                        LEFT JOIN users AS sender ON sender.id = message.sender_id
                        WHERE message.id = :messageId
                        """)
                .param("messageId", messageId)
                .query((rs, rowNum) -> new MessageRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("thread_id", UUID.class),
                        rs.getObject("sender_id", UUID.class),
                        rs.getString("sender_display_name"),
                        rs.getString("sender_type"),
                        rs.getString("body"),
                        instant(rs, "created_at"),
                        rs.getString("attachments_json")))
                .optional();
        return row.map(this::toMessageResponse);
    }

    private MessageResponse toMessageResponse(MessageRow row) {
        List<AttachmentSummary> attachments = objectMapper.readValue(row.attachmentsJson(), ATTACHMENT_LIST);
        return new MessageResponse(row.id(), row.threadId(), row.senderId(), row.senderDisplayName(),
                row.senderType(), row.body(), row.createdAt(), attachments);
    }

    private Cursor parseCursor(String rawCursor) {
        if (rawCursor == null) {
            return null;
        }
        if (rawCursor.isBlank() || rawCursor.length() > 512) {
            throw ApiProblemException.badRequest("The message cursor is malformed.");
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(rawCursor), StandardCharsets.UTF_8);
            int separator = decoded.indexOf('|');
            if (separator <= 0 || separator != decoded.lastIndexOf('|')) {
                throw new IllegalArgumentException("Invalid cursor payload");
            }
            Instant createdAt = Instant.parse(decoded.substring(0, separator));
            UUID id = UUID.fromString(decoded.substring(separator + 1));
            return new Cursor(createdAt, id);
        } catch (IllegalArgumentException exception) {
            throw ApiProblemException.badRequest("The message cursor is malformed.");
        }
    }

    private static String encodeCursor(Instant createdAt, UUID id) {
        String value = DateTimeFormatter.ISO_INSTANT.format(createdAt) + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private ThreadResponse mapThread(ResultSet rs) throws SQLException {
        return new ThreadResponse(rs.getObject("id", UUID.class), rs.getObject("repo_id", UUID.class),
                rs.getObject("student_id", UUID.class), rs.getString("student_display_name"),
                rs.getString("student_email"), rs.getString("title"),
                ThreadStatus.valueOf(rs.getString("status")), instant(rs, "last_message_at"),
                instant(rs, "created_at"), instant(rs, "updated_at"), aiReview(rs));
    }

    private ThreadAiReview aiReview(ResultSet rs) throws SQLException {
        String status = rs.getString("ai_review_status");
        if (status == null) {
            return null;
        }
        String sourcesJson = rs.getString("ai_review_sources");
        List<ThreadAiReviewSource> sources = sourcesJson == null
                ? List.of() : objectMapper.readValue(sourcesJson, AI_REVIEW_SOURCE_LIST);
        return new ThreadAiReview(status, rs.getString("ai_review_verdict"),
                rs.getString("ai_review_short_note"), sources,
                instant(rs, "ai_review_updated_at"), rs.getString("ai_review_error"),
                Boolean.TRUE.equals(rs.getObject("ai_review_is_stale", Boolean.class)));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getTimestamp(column).toInstant();
    }

    private static List<UUID> normalizeIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<UUID> unique = new HashSet<>(ids);
        if (unique.size() != ids.size()) {
            throw ApiProblemException.badRequest("attachmentIds must not contain duplicates.");
        }
        return new ArrayList<>(unique);
    }

    private record Cursor(Instant createdAt, UUID id) {
    }

    private record MessageRow(UUID id, UUID threadId, UUID senderId, String senderDisplayName,
                              String senderType, String body, Instant createdAt, String attachmentsJson) {
    }
}
