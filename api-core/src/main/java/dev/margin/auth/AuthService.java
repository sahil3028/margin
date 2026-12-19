package dev.margin.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import dev.margin.api.ApiProblemException;
import dev.margin.auth.AuthDtos.AuthResponse;
import dev.margin.auth.AuthDtos.CurrentUserResponse;
import dev.margin.auth.AuthDtos.LoginRequest;
import dev.margin.auth.AuthDtos.RegisterRequest;
import dev.margin.auth.AuthDtos.UserResponse;
import dev.margin.db.RlsTransactionRunner;
import dev.margin.security.JwtTokenService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    // A fixed Argon2id hash keeps unknown-email login attempts on the same password-check path.
    private static final String DUMMY_PASSWORD_HASH =
            "$argon2id$v=19$m=16384,t=2,p=1$E6sxft20VMWsWrOhVdL6Eg$C8Cd/22yvdhBUcq3f1wTpWBBJi65K9d077oYHk/V3O0";

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final Clock clock;
    private final long refreshTtlDays;

    public AuthService(JdbcClient jdbcClient, RlsTransactionRunner rlsTransactionRunner,
                       PasswordEncoder passwordEncoder, JwtTokenService jwtTokenService, Clock clock,
                       @Value("${margin.security.refresh.ttl-days:14}") long refreshTtlDays) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
        this.clock = clock;
        this.refreshTtlDays = refreshTtlDays;
    }

    public IssuedSession register(RegisterRequest request) {
        String email = normalizeEmail(request.email());
        String displayName = request.displayName().strip();
        String passwordHash = passwordEncoder.encode(request.password());
        UUID userId = UUID.randomUUID();
        RefreshTokenMaterial refresh = newRefreshToken(UUID.randomUUID());

        try {
            UserRow user = rlsTransactionRunner.runAsUser(userId, () -> {
                UserRow inserted = jdbcClient.sql("""
                                INSERT INTO users (id, email, display_name, password_hash)
                                VALUES (:id, :email, :displayName, :passwordHash)
                                RETURNING id, email, display_name, password_hash, created_at
                                """)
                        .param("id", userId)
                        .param("email", email)
                        .param("displayName", displayName)
                        .param("passwordHash", passwordHash)
                        .query(AuthService::mapUser)
                        .single();
                insertRefreshToken(inserted.id(), refresh);
                return inserted;
            });
            return issuedSession(user, refresh.rawToken());
        } catch (DataIntegrityViolationException exception) {
            throw ApiProblemException.conflict("An account with this email already exists.");
        }
    }

    public IssuedSession login(LoginRequest request) {
        String email = normalizeEmail(request.email());
        Optional<UserRow> candidate = rlsTransactionRunner.runAsAnonymous(() -> jdbcClient.sql(
                        "SELECT id, email, display_name, password_hash, created_at " +
                                "FROM public.app_auth_user_by_email(:email)")
                .param("email", email)
                .query(AuthService::mapUser)
                .optional());

        String storedHash = candidate.map(UserRow::passwordHash)
                .filter(hash -> hash != null)
                .orElse(DUMMY_PASSWORD_HASH);
        boolean passwordMatches = passwordEncoder.matches(request.password(), storedHash);
        if (candidate.isEmpty() || candidate.get().passwordHash() == null || !passwordMatches) {
            throw ApiProblemException.unauthorized("Invalid email or password.");
        }

        UserRow user = candidate.get();
        RefreshTokenMaterial refresh = newRefreshToken(UUID.randomUUID());
        rlsTransactionRunner.runAsUser(user.id(), () -> {
            insertRefreshToken(user.id(), refresh);
            return null;
        });
        return issuedSession(user, refresh.rawToken());
    }

    public IssuedSession refresh(String rawToken) {
        if (!isValidRawRefreshToken(rawToken)) {
            throw ApiProblemException.unauthorized("Invalid refresh token.", true);
        }
        String tokenHash = hashToken(rawToken);
        RefreshAttempt attempt = rlsTransactionRunner.runAsRefreshTokenHash(tokenHash, () -> {
            Optional<RefreshTokenRow> found = jdbcClient.sql("""
                            SELECT id, user_id, family_id, expires_at, revoked_at, replaced_by
                            FROM refresh_tokens
                            WHERE token_hash = :tokenHash
                            FOR UPDATE
                            """)
                    .param("tokenHash", tokenHash)
                    .query((rs, rowNum) -> new RefreshTokenRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("user_id", UUID.class),
                            rs.getObject("family_id", UUID.class),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant(),
                            rs.getObject("replaced_by", UUID.class)))
                    .optional();

            if (found.isEmpty()) {
                return RefreshAttempt.rejected("Invalid refresh token.");
            }

            RefreshTokenRow existing = found.get();
            rlsTransactionRunner.switchToUser(existing.userId());

            if (existing.revokedAt() != null || existing.replacedBy() != null) {
                revokeFamily(existing.familyId());
                return RefreshAttempt.rejected("Refresh token reuse detected; session revoked.");
            }

            if (!existing.expiresAt().isAfter(clock.instant())) {
                jdbcClient.sql("UPDATE refresh_tokens SET revoked_at = now() WHERE id = :id AND revoked_at IS NULL")
                        .param("id", existing.id())
                        .update();
                return RefreshAttempt.rejected("Refresh token expired.");
            }

            RefreshTokenMaterial replacement = newRefreshToken(existing.familyId());
            insertRefreshToken(existing.userId(), replacement);
            int updated = jdbcClient.sql("""
                            UPDATE refresh_tokens
                            SET revoked_at = now(), replaced_by = :replacementId
                            WHERE id = :id AND revoked_at IS NULL AND replaced_by IS NULL
                            """)
                    .param("replacementId", replacement.id())
                    .param("id", existing.id())
                    .update();
            if (updated != 1) {
                throw new IllegalStateException("Refresh token rotation lost its row lock.");
            }

            UserRow user = findCurrentUser(existing.userId());
            return RefreshAttempt.rotated(issuedSession(user, replacement.rawToken()));
        });

        if (attempt.session() == null) {
            throw ApiProblemException.unauthorized(attempt.failureDetail(), true);
        }
        return attempt.session();
    }

    public void logout(String rawToken) {
        if (!isValidRawRefreshToken(rawToken)) {
            return;
        }
        String tokenHash = hashToken(rawToken);
        rlsTransactionRunner.runAsRefreshTokenHash(tokenHash, () -> {
            Optional<RefreshTokenRow> found = jdbcClient.sql("""
                            SELECT id, user_id, family_id, expires_at, revoked_at, replaced_by
                            FROM refresh_tokens
                            WHERE token_hash = :tokenHash
                            FOR UPDATE
                            """)
                    .param("tokenHash", tokenHash)
                    .query((rs, rowNum) -> new RefreshTokenRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("user_id", UUID.class),
                            rs.getObject("family_id", UUID.class),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant(),
                            rs.getObject("replaced_by", UUID.class)))
                    .optional();
            found.ifPresent(token -> {
                rlsTransactionRunner.switchToUser(token.userId());
                revokeFamily(token.familyId());
            });
            return null;
        });
    }

    public CurrentUserResponse currentUser(UUID userId) {
        return rlsTransactionRunner.runAsUser(userId, () -> jdbcClient.sql("""
                        SELECT id, email, display_name, created_at
                        FROM users
                        WHERE id = :userId
                        """)
                .param("userId", userId)
                .query((rs, rowNum) -> new CurrentUserResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("display_name"),
                        rs.getTimestamp("created_at").toInstant()))
                .optional()
                .orElseThrow(() -> ApiProblemException.unauthorized("The account is no longer available.")));
    }

    private UserRow findCurrentUser(UUID userId) {
        return jdbcClient.sql("""
                        SELECT id, email, display_name, password_hash, created_at
                        FROM users
                        WHERE id = :userId
                        """)
                .param("userId", userId)
                .query(AuthService::mapUser)
                .single();
    }

    private void insertRefreshToken(UUID userId, RefreshTokenMaterial refresh) {
        jdbcClient.sql("""
                        INSERT INTO refresh_tokens (id, user_id, family_id, token_hash, expires_at)
                        VALUES (:id, :userId, :familyId, :tokenHash, :expiresAt)
                        """)
                .param("id", refresh.id())
                .param("userId", userId)
                .param("familyId", refresh.familyId())
                .param("tokenHash", refresh.tokenHash())
                .param("expiresAt", OffsetDateTime.ofInstant(refresh.expiresAt(), ZoneOffset.UTC))
                .update();
    }

    private void revokeFamily(UUID familyId) {
        jdbcClient.sql("""
                        UPDATE refresh_tokens
                        SET revoked_at = now()
                        WHERE family_id = :familyId AND revoked_at IS NULL
                        """)
                .param("familyId", familyId)
                .update();
    }

    private RefreshTokenMaterial newRefreshToken(UUID familyId) {
        byte[] random = new byte[32];
        SECURE_RANDOM.nextBytes(random);
        String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        Instant expiresAt = clock.instant().plus(refreshTtlDays, ChronoUnit.DAYS);
        return new RefreshTokenMaterial(UUID.randomUUID(), familyId, rawToken, hashToken(rawToken), expiresAt);
    }

    private IssuedSession issuedSession(UserRow user, String refreshToken) {
        return new IssuedSession(
                new AuthResponse(jwtTokenService.create(user.id(), user.email()),
                        jwtTokenService.accessTtlSeconds(),
                        new UserResponse(user.id(), user.email(), user.displayName())),
                refreshToken);
    }

    private static UserRow mapUser(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new UserRow(rs.getObject("id", UUID.class), rs.getString("email"),
                rs.getString("display_name"), rs.getString("password_hash"),
                rs.getTimestamp("created_at").toInstant());
    }

    public static String normalizeEmail(String email) {
        return email.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isValidRawRefreshToken(String token) {
        if (token == null || token.length() != 43) {
            return false;
        }
        try {
            return Base64.getUrlDecoder().decode(token).length == 32;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public record IssuedSession(AuthResponse response, String refreshToken) {
    }

    private record UserRow(UUID id, String email, String displayName, String passwordHash, Instant createdAt) {
    }

    private record RefreshTokenMaterial(UUID id, UUID familyId, String rawToken, String tokenHash, Instant expiresAt) {
    }

    private record RefreshTokenRow(UUID id, UUID userId, UUID familyId, Instant expiresAt,
                                   Instant revokedAt, UUID replacedBy) {
    }

    private record RefreshAttempt(IssuedSession session, String failureDetail) {
        private static RefreshAttempt rotated(IssuedSession session) {
            return new RefreshAttempt(session, null);
        }

        private static RefreshAttempt rejected(String detail) {
            return new RefreshAttempt(null, detail);
        }
    }
}
