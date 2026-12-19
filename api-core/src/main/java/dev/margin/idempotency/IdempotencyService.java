package dev.margin.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import dev.margin.api.ApiProblemException;
import dev.margin.db.RlsTransactionRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/** Stores a successful write response atomically with the write it protects. */
@Service
public class IdempotencyService {

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;
    private final ObjectMapper objectMapper;

    public IdempotencyService(JdbcClient jdbcClient, RlsTransactionRunner rlsTransactionRunner,
                              ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
        this.objectMapper = objectMapper;
    }

    public <T> Result<T> execute(UUID userId, String rawKey, String httpMethod, String requestPath,
                                 int statusCode, Class<T> responseType, Supplier<T> operation) {
        validate(rawKey);
        return rlsTransactionRunner.runAsUser(userId, () -> executeInCurrentTransaction(
                userId, rawKey, httpMethod, requestPath, statusCode, responseType, operation));
    }

    /**
     * Performs the DB-backed idempotency reservation inside an existing user RLS transaction.
     * This supports write flows that must commit before performing an external side effect.
     */
    public <T> Result<T> executeInCurrentTransaction(UUID userId, String rawKey,
                                                      String httpMethod, String requestPath,
                                                      int statusCode, Class<T> responseType,
                                                      Supplier<T> operation) {
        validate(rawKey);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Idempotency must run inside the caller's RLS transaction.");
        }
        boolean userContextMatches = Boolean.TRUE.equals(jdbcClient.sql(
                        "SELECT app_current_user_id() = :userId")
                .param("userId", userId)
                .query(Boolean.class)
                .single());
        if (!userContextMatches) {
            throw new IllegalStateException("Idempotency user does not match the active RLS context.");
        }
        if (rawKey == null || rawKey.isBlank()) {
            return new Result<>(statusCode, operation.get(), false);
        }

        String keyHash = sha256Hex(rawKey);
        jdbcClient.sql("""
                        DELETE FROM idempotency_keys
                        WHERE user_id = :userId AND key_hash = :keyHash AND expires_at <= now()
                        """)
                .param("userId", userId)
                .param("keyHash", keyHash)
                .update();

        Optional<UUID> reservation = jdbcClient.sql("""
                        INSERT INTO idempotency_keys (user_id, key_hash, http_method, request_path, expires_at)
                        VALUES (:userId, :keyHash, :httpMethod, :requestPath, now() + interval '24 hours')
                        ON CONFLICT (user_id, key_hash) DO NOTHING
                        RETURNING id
                        """)
                .param("userId", userId)
                .param("keyHash", keyHash)
                .param("httpMethod", httpMethod)
                .param("requestPath", requestPath)
                .query(UUID.class)
                .optional();

        if (reservation.isEmpty()) {
            return replay(userId, keyHash, httpMethod, requestPath, responseType);
        }

        T response = operation.get();
        String responseJson = objectMapper.writeValueAsString(response);
        int updated = jdbcClient.sql("""
                        UPDATE idempotency_keys
                        SET status_code = :statusCode, response_body = CAST(:responseBody AS jsonb)
                        WHERE id = :id AND user_id = :userId
                        """)
                .param("statusCode", statusCode)
                .param("responseBody", responseJson)
                .param("id", reservation.get())
                .param("userId", userId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("The idempotency reservation could not be completed.");
        }
        return new Result<>(statusCode, response, false);
    }

    private <T> Result<T> replay(UUID userId, String keyHash, String httpMethod,
                                 String requestPath, Class<T> responseType) {
        Optional<CachedResponse> cached = jdbcClient.sql("""
                        SELECT http_method, request_path, status_code, response_body::text AS response_json
                        FROM idempotency_keys
                        WHERE user_id = :userId AND key_hash = :keyHash AND expires_at > now()
                        FOR UPDATE
                        """)
                .param("userId", userId)
                .param("keyHash", keyHash)
                .query((rs, rowNum) -> new CachedResponse(
                        rs.getString("http_method"), rs.getString("request_path"),
                        (Integer) rs.getObject("status_code"), rs.getString("response_json")))
                .optional();

        CachedResponse response = cached.orElseThrow(() -> ApiProblemException.conflict(
                "The idempotency request could not be completed. Retry with a new key."));
        if (!response.httpMethod().equals(httpMethod) || !response.requestPath().equals(requestPath)) {
            throw ApiProblemException.conflict("Idempotency-Key already used with a different request");
        }
        if (response.statusCode() == null || response.responseJson() == null) {
            throw ApiProblemException.conflict("The idempotency request is still being processed.");
        }
        return new Result<>(response.statusCode(), objectMapper.readValue(response.responseJson(), responseType), true);
    }

    private static void validate(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return;
        }
        if (rawKey.length() > 128 || rawKey.chars().anyMatch(character -> character < 0x20 || character > 0x7e)) {
            throw ApiProblemException.badRequest("Idempotency-Key must contain 1 to 128 printable ASCII characters.");
        }
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public record Result<T>(int statusCode, T body, boolean replayed) {
    }

    private record CachedResponse(String httpMethod, String requestPath, Integer statusCode, String responseJson) {
    }
}
