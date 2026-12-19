package dev.margin.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.margin.api.ApiProblemException;
import dev.margin.auth.AuthService;
import dev.margin.db.RlsTransactionRunner;
import dev.margin.repo.RepositoryDtos.AddMemberRequest;
import dev.margin.repo.RepositoryDtos.CreateRepositoryRequest;
import dev.margin.repo.RepositoryDtos.MemberResponse;
import dev.margin.repo.RepositoryDtos.PatchRepositoryRequest;
import dev.margin.repo.RepositoryDtos.RepositoryResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class RepositoryService {

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;

    public RepositoryService(JdbcClient jdbcClient, RlsTransactionRunner rlsTransactionRunner) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
    }

    public RepositoryResponse create(UUID userId, CreateRepositoryRequest request) {
        try {
            return rlsTransactionRunner.runAsUser(userId, () -> {
                RepositoryResponse repository = jdbcClient.sql("""
                                INSERT INTO repositories
                                    (owner_id, slug, title, description, task_prompt, constraints_markdown, student_ai_mode)
                                VALUES
                                    (:ownerId, :slug, :title, :description, :taskPrompt, :constraintsMarkdown, :studentAiMode)
                                RETURNING id, owner_id, slug, title, description, task_prompt,
                                          constraints_markdown, student_ai_mode, created_at, updated_at
                                """)
                        .param("ownerId", userId)
                        .param("slug", request.slug())
                        .param("title", request.title().strip())
                        .param("description", stripToNull(request.description()))
                        .param("taskPrompt", request.taskPrompt().strip())
                        .param("constraintsMarkdown", stripToNull(request.constraintsMarkdown()))
                        .param("studentAiMode", (request.studentAiMode() == null
                                ? StudentAiMode.CONCEPTS_ONLY : request.studentAiMode()).name())
                        .query((rs, rowNum) -> mapRepository(rs, RepoRole.OWNER))
                        .single();
                jdbcClient.sql("""
                                INSERT INTO repo_memberships (repo_id, user_id, role)
                                VALUES (:repoId, :userId, 'OWNER')
                                """)
                        .param("repoId", repository.id())
                        .param("userId", userId)
                        .update();
                return repository;
            });
        } catch (DataIntegrityViolationException exception) {
            throw ApiProblemException.conflict("A repository with this slug already exists for this owner.");
        }
    }

    public List<RepositoryResponse> list(UUID userId) {
        return rlsTransactionRunner.runAsUser(userId, () -> jdbcClient.sql("""
                        SELECT r.id, r.owner_id, r.slug, r.title, r.description, r.task_prompt,
                               CASE WHEN membership.role IN ('OWNER', 'REVIEWER')
                                    THEN r.constraints_markdown ELSE NULL END AS constraints_markdown,
                               r.student_ai_mode, membership.role, r.created_at, r.updated_at
                        FROM repositories AS r
                        JOIN repo_memberships AS membership
                          ON membership.repo_id = r.id AND membership.user_id = :userId
                        ORDER BY r.created_at DESC, r.id
                        """)
                .param("userId", userId)
                .query((rs, rowNum) -> mapRepository(rs, RepoRole.valueOf(rs.getString("role"))))
                .list());
    }

    public RepositoryResponse get(UUID userId, UUID repositoryId) {
        return rlsTransactionRunner.runAsUser(userId, () -> findRepository(userId, repositoryId)
                .orElseThrow(() -> ApiProblemException.notFound("Repository not found.")));
    }

    public RepositoryResponse patch(UUID userId, UUID repositoryId, PatchRepositoryRequest request) {
        validatePatch(request);
        return rlsTransactionRunner.runAsUser(userId, () -> {
            RepoRole role = requiredRole(repositoryId, userId);
            requireReviewer(role);

            RepositoryResponse updated = jdbcClient.sql("""
                            UPDATE repositories
                            SET title = CASE WHEN :titlePresent THEN :title ELSE title END,
                                description = CASE WHEN :descriptionPresent THEN :description ELSE description END,
                                task_prompt = CASE WHEN :taskPromptPresent THEN :taskPrompt ELSE task_prompt END,
                                constraints_markdown = CASE WHEN :constraintsPresent
                                                            THEN :constraintsMarkdown ELSE constraints_markdown END,
                                student_ai_mode = CASE WHEN :studentAiModePresent
                                                       THEN :studentAiMode ELSE student_ai_mode END,
                                updated_at = now()
                            WHERE id = :repositoryId
                            RETURNING id, owner_id, slug, title, description, task_prompt,
                                      constraints_markdown, student_ai_mode, created_at, updated_at
                            """)
                    .param("titlePresent", request.titlePresent())
                    .param("title", request.title() == null ? null : request.title().strip())
                    .param("descriptionPresent", request.descriptionPresent())
                    .param("description", stripToNull(request.description()))
                    .param("taskPromptPresent", request.taskPromptPresent())
                    .param("taskPrompt", request.taskPrompt() == null ? null : request.taskPrompt().strip())
                    .param("constraintsPresent", request.constraintsMarkdownPresent())
                    .param("constraintsMarkdown", stripToNull(request.constraintsMarkdown()))
                    .param("studentAiModePresent", request.studentAiModePresent())
                    .param("studentAiMode", request.studentAiMode() == null ? null : request.studentAiMode().name())
                    .param("repositoryId", repositoryId)
                    .query((rs, rowNum) -> mapRepository(rs, role))
                    .optional()
                    .orElseThrow(() -> ApiProblemException.notFound("Repository not found."));
            return updated;
        });
    }

    public void delete(UUID userId, UUID repositoryId) {
        rlsTransactionRunner.runAsUser(userId, () -> {
            RepoRole role = requiredRole(repositoryId, userId);
            if (role != RepoRole.OWNER) {
                throw ApiProblemException.forbidden("Only a repository owner can delete the repository.");
            }
            int deleted = jdbcClient.sql("DELETE FROM repositories WHERE id = :repositoryId")
                    .param("repositoryId", repositoryId)
                    .update();
            if (deleted != 1) {
                throw ApiProblemException.notFound("Repository not found.");
            }
            return null;
        });
    }

    public List<MemberResponse> members(UUID userId, UUID repositoryId) {
        return rlsTransactionRunner.runAsUser(userId, () -> {
            requireReviewer(requiredRole(repositoryId, userId));
            return jdbcClient.sql("""
                            SELECT membership.user_id, account.email, account.display_name,
                                   membership.role, membership.joined_at
                            FROM repo_memberships AS membership
                            JOIN users AS account ON account.id = membership.user_id
                            WHERE membership.repo_id = :repositoryId
                            ORDER BY CASE membership.role WHEN 'OWNER' THEN 0 WHEN 'REVIEWER' THEN 1 ELSE 2 END,
                                     account.email
                            """)
                    .param("repositoryId", repositoryId)
                    .query((rs, rowNum) -> mapMember(rs))
                    .list();
        });
    }

    public MemberResponse addMember(UUID userId, UUID repositoryId, AddMemberRequest request) {
        return rlsTransactionRunner.runAsUser(userId, () -> {
            RepoRole actorRole = requiredRole(repositoryId, userId);
            requireReviewer(actorRole);
            if (request.role() == RepoRole.OWNER) {
                throw ApiProblemException.badRequest("A membership request cannot assign the OWNER role.");
            }
            if (request.role() == RepoRole.REVIEWER && actorRole != RepoRole.OWNER) {
                throw ApiProblemException.forbidden("Only a repository owner can assign the REVIEWER role.");
            }

            String email = AuthService.normalizeEmail(request.email());
            Optional<UUID> targetUserId = jdbcClient.sql("SELECT public.app_user_id_by_email(:email)")
                    .param("email", email)
                    .query(UUID.class)
                    .optional();
            UUID memberId = targetUserId.orElseThrow(() -> ApiProblemException.notFound("User not found."));

            Optional<MemberResponse> upserted = jdbcClient.sql("""
                            INSERT INTO repo_memberships (repo_id, user_id, role)
                            VALUES (:repositoryId, :memberId, :requestedRole)
                            ON CONFLICT (repo_id, user_id) DO UPDATE
                            SET role = EXCLUDED.role
                            WHERE repo_memberships.role <> 'OWNER'
                              AND (:actorRole = 'OWNER' OR repo_memberships.role <> 'REVIEWER')
                            RETURNING user_id, role, joined_at
                            """)
                    .param("repositoryId", repositoryId)
                    .param("memberId", memberId)
                    .param("requestedRole", request.role().name())
                    .param("actorRole", actorRole.name())
                    .query((rs, rowNum) -> new MembershipRow(
                            rs.getObject("user_id", UUID.class),
                            RepoRole.valueOf(rs.getString("role")),
                            rs.getTimestamp("joined_at").toInstant()))
                    .optional()
                    .map(row -> loadMember(repositoryId, row.userId()));
            if (upserted.isPresent()) {
                return upserted.get();
            }

            RepoRole existingRole = membershipRole(repositoryId, memberId)
                    .orElseThrow(() -> ApiProblemException.conflict("The membership could not be created."));
            if (existingRole == RepoRole.OWNER) {
                throw ApiProblemException.conflict("The repository owner membership cannot be overwritten.");
            }
            throw ApiProblemException.forbidden("A reviewer cannot modify another reviewer membership.");
        });
    }

    public void removeMember(UUID userId, UUID repositoryId, UUID memberUserId) {
        rlsTransactionRunner.runAsUser(userId, () -> {
            RepoRole actorRole = requiredRole(repositoryId, userId);
            requireReviewer(actorRole);
            RepoRole targetRole = membershipRole(repositoryId, memberUserId)
                    .orElseThrow(() -> ApiProblemException.notFound("Repository member not found."));
            if (targetRole == RepoRole.OWNER) {
                throw ApiProblemException.forbidden("The repository owner cannot be removed.");
            }
            if (actorRole != RepoRole.OWNER && targetRole != RepoRole.SUBMITTER) {
                throw ApiProblemException.forbidden("A reviewer can remove submitters only.");
            }
            jdbcClient.sql("DELETE FROM repo_memberships WHERE repo_id = :repositoryId AND user_id = :memberId")
                    .param("repositoryId", repositoryId)
                    .param("memberId", memberUserId)
                    .update();
            return null;
        });
    }

    private Optional<RepositoryResponse> findRepository(UUID userId, UUID repositoryId) {
        return jdbcClient.sql("""
                        SELECT r.id, r.owner_id, r.slug, r.title, r.description, r.task_prompt,
                               CASE WHEN membership.role IN ('OWNER', 'REVIEWER')
                                    THEN r.constraints_markdown ELSE NULL END AS constraints_markdown,
                               r.student_ai_mode, membership.role, r.created_at, r.updated_at
                        FROM repositories AS r
                        JOIN repo_memberships AS membership
                          ON membership.repo_id = r.id AND membership.user_id = :userId
                        WHERE r.id = :repositoryId
                        """)
                .param("userId", userId)
                .param("repositoryId", repositoryId)
                .query((rs, rowNum) -> mapRepository(rs, RepoRole.valueOf(rs.getString("role"))))
                .optional();
    }

    private RepoRole requiredRole(UUID repositoryId, UUID userId) {
        return membershipRole(repositoryId, userId)
                .orElseThrow(() -> ApiProblemException.forbidden("Repository membership is required."));
    }

    private Optional<RepoRole> membershipRole(UUID repositoryId, UUID userId) {
        return jdbcClient.sql("""
                        SELECT role FROM repo_memberships
                        WHERE repo_id = :repositoryId AND user_id = :userId
                        """)
                .param("repositoryId", repositoryId)
                .param("userId", userId)
                .query(String.class)
                .optional()
                .map(RepoRole::valueOf);
    }

    private MemberResponse loadMember(UUID repositoryId, UUID memberId) {
        return jdbcClient.sql("""
                        SELECT membership.user_id, account.email, account.display_name,
                               membership.role, membership.joined_at
                        FROM repo_memberships AS membership
                        JOIN users AS account ON account.id = membership.user_id
                        WHERE membership.repo_id = :repositoryId AND membership.user_id = :memberId
                        """)
                .param("repositoryId", repositoryId)
                .param("memberId", memberId)
                .query((rs, rowNum) -> mapMember(rs))
                .single();
    }

    private static RepositoryResponse mapRepository(ResultSet rs, RepoRole role) throws SQLException {
        return new RepositoryResponse(
                rs.getObject("id", UUID.class),
                rs.getObject("owner_id", UUID.class),
                rs.getString("slug"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("task_prompt"),
                rs.getString("constraints_markdown"),
                StudentAiMode.valueOf(rs.getString("student_ai_mode")),
                role,
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static MemberResponse mapMember(ResultSet rs) throws SQLException {
        return new MemberResponse(
                rs.getObject("user_id", UUID.class),
                rs.getString("email"),
                rs.getString("display_name"),
                RepoRole.valueOf(rs.getString("role")),
                rs.getTimestamp("joined_at").toInstant());
    }

    private static String stripToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static void requireReviewer(RepoRole role) {
        if (role != RepoRole.OWNER && role != RepoRole.REVIEWER) {
            throw ApiProblemException.forbidden("OWNER or REVIEWER membership is required.");
        }
    }

    private static void validatePatch(PatchRepositoryRequest request) {
        if (!request.hasChanges()) {
            throw ApiProblemException.badRequest("At least one repository field must be provided.");
        }
        if (request.titlePresent() && (request.title() == null || request.title().isBlank()
                || request.title().length() > 200)) {
            throw ApiProblemException.badRequest("title must be non-blank and at most 200 characters.");
        }
        if (request.descriptionPresent() && request.description() != null && request.description().length() > 5000) {
            throw ApiProblemException.badRequest("description must be at most 5000 characters.");
        }
        if (request.taskPromptPresent() && (request.taskPrompt() == null || request.taskPrompt().isBlank()
                || request.taskPrompt().length() > 50000)) {
            throw ApiProblemException.badRequest("taskPrompt must be non-blank and at most 50000 characters.");
        }
        if (request.constraintsMarkdownPresent() && request.constraintsMarkdown() != null
                && request.constraintsMarkdown().length() > 100000) {
            throw ApiProblemException.badRequest("constraintsMarkdown must be at most 100000 characters.");
        }
    }

    private record MembershipRow(UUID userId, RepoRole role, Instant joinedAt) {
    }
}
