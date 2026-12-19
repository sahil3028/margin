package dev.margin.ai;

import java.util.UUID;

import dev.margin.api.ApiProblemException;
import dev.margin.db.RlsTransactionRunner;
import dev.margin.repo.RepoRole;
import dev.margin.repo.StudentAiMode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Short, RLS-scoped authorization lookups used before any limiter or AI network operation. */
@Service
public class AiGatewayService {

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;

    public AiGatewayService(JdbcClient jdbcClient, RlsTransactionRunner rlsTransactionRunner) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
    }

    public AuthorizedThread authorizeMentor(UUID userId, UUID threadId) {
        return rlsTransactionRunner.runAsUser(userId, () -> jdbcClient.sql("""
                        SELECT thread.repo_id, membership.role
                        FROM threads AS thread
                        JOIN repo_memberships AS membership
                          ON membership.repo_id = thread.repo_id AND membership.user_id = :userId
                        WHERE thread.id = :threadId
                        """)
                .param("userId", userId)
                .param("threadId", threadId)
                .query((rs, rowNum) -> new AuthorizedThread(
                        rs.getObject("repo_id", UUID.class),
                        RepoRole.valueOf(rs.getString("role")),
                        null))
                .optional()
                .map(thread -> {
                    if (thread.role() == RepoRole.SUBMITTER) {
                        throw ApiProblemException.forbidden("Only repository reviewers can request mentor review.");
                    }
                    return thread;
                })
                .orElseThrow(() -> ApiProblemException.notFound("Thread not found.")));
    }

    public AuthorizedThread authorizeStudent(UUID userId, UUID threadId) {
        return rlsTransactionRunner.runAsUser(userId, () -> jdbcClient.sql("""
                        SELECT thread.repo_id, repository.student_ai_mode, membership.role
                        FROM threads AS thread
                        JOIN repositories AS repository ON repository.id = thread.repo_id
                        JOIN repo_memberships AS membership
                          ON membership.repo_id = thread.repo_id AND membership.user_id = :userId
                        WHERE thread.id = :threadId AND thread.student_id = :userId
                        """)
                .param("threadId", threadId)
                .param("userId", userId)
                .query((rs, rowNum) -> new AuthorizedThread(
                        rs.getObject("repo_id", UUID.class),
                        RepoRole.valueOf(rs.getString("role")),
                        StudentAiMode.valueOf(rs.getString("student_ai_mode"))))
                .optional()
                .map(thread -> {
                    if (thread.role() != RepoRole.SUBMITTER) {
                        throw ApiProblemException.forbidden("Student AI help is only available to submitter members.");
                    }
                    if (thread.studentAiMode() == StudentAiMode.OFF) {
                        throw ApiProblemException.forbidden("Student AI help is disabled for this repository.");
                    }
                    return thread;
                })
                .orElseThrow(() -> ApiProblemException.notFound("Thread not found.")));
    }

    public AuthorizedRepository authorizeRepository(UUID userId, UUID repositoryId) {
        return rlsTransactionRunner.runAsUser(userId, () -> jdbcClient.sql("""
                        SELECT membership.role, repository.student_ai_mode
                        FROM repositories AS repository
                        JOIN repo_memberships AS membership
                          ON membership.repo_id = repository.id AND membership.user_id = :userId
                        WHERE repository.id = :repositoryId
                        """)
                .param("userId", userId)
                .param("repositoryId", repositoryId)
                .query((rs, rowNum) -> {
                    RepoRole role = RepoRole.valueOf(rs.getString("role"));
                    StudentAiMode studentAiMode = StudentAiMode.valueOf(rs.getString("student_ai_mode"));
                    String mode = role == RepoRole.SUBMITTER ? "STUDENT" : "MENTOR";
                    return new AuthorizedRepository(mode, studentAiMode);
                })
                .optional()
                .map(repository -> {
                    if (repository.mode().equals("STUDENT")
                            && repository.studentAiMode() == StudentAiMode.OFF) {
                        throw ApiProblemException.forbidden("Student AI help is disabled for this repository.");
                    }
                    return repository;
                })
                .orElseThrow(() -> ApiProblemException.notFound("Repository not found.")));
    }

    public record AuthorizedThread(UUID repoId, RepoRole role, StudentAiMode studentAiMode) {
    }

    public record AuthorizedRepository(String mode, StudentAiMode studentAiMode) {
    }
}
