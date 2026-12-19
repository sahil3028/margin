package dev.margin.db;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs database work with transaction-local tenant context on the pooled runtime datasource. */
@Component
public class RlsTransactionRunner {

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactionTemplate;

    public RlsTransactionRunner(JdbcClient jdbcClient,
                               org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.jdbcClient = jdbcClient;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public <T> T runAsUser(UUID userId, Supplier<T> action) {
        Objects.requireNonNull(userId, "userId must be present for tenant-scoped work");
        return executeWithContext(userId.toString(), "", "", action);
    }

    public <T> T runAsStudentRagContext(UUID userId, Supplier<T> action) {
        Objects.requireNonNull(userId, "userId must be present for tenant-scoped work");
        return executeWithContext(userId.toString(), "true", "", action);
    }

    public <T> T runAsAnonymous(Supplier<T> action) {
        return executeWithContext("", "", "", action);
    }

    /**
     * Opens the narrowly scoped RLS path that can locate exactly one presented refresh-token hash.
     * Call {@link #switchToUser(UUID)} after locking the token row before reading or mutating its family.
     */
    public <T> T runAsRefreshTokenHash(String tokenHash, Supplier<T> action) {
        Objects.requireNonNull(tokenHash, "tokenHash must be present");
        if (tokenHash.isBlank()) {
            throw new IllegalArgumentException("tokenHash must not be blank");
        }
        return executeWithContext("", "", tokenHash, action);
    }

    /** Switches the current transaction from the token-hash lookup policy to the user's normal RLS scope. */
    public void switchToUser(UUID userId) {
        Objects.requireNonNull(userId, "userId must be present for tenant-scoped work");
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("A user RLS context can only be set inside an active transaction");
        }
        setLocal("app.current_user_id", userId.toString());
        setLocal("app.student_rag_context", "");
        setLocal("app.refresh_token_hash", "");
    }

    private <T> T executeWithContext(String userId, String studentRagContext,
                                     String refreshTokenHash, Supplier<T> action) {
        Objects.requireNonNull(action, "action must be present");
        return transactionTemplate.execute(status -> {
            setLocal("app.current_user_id", userId);
            setLocal("app.student_rag_context", studentRagContext);
            setLocal("app.refresh_token_hash", refreshTokenHash);
            if (userId.isEmpty() && !isCurrentUserUnset()) {
                throw new IllegalStateException("Anonymous database context must fail closed");
            }
            return action.get();
        });
    }

    private void setLocal(String setting, String value) {
        jdbcClient.sql("SELECT set_config(:setting, :value, true)")
                .param("setting", setting)
                .param("value", value)
                .query(String.class)
                .single();
    }

    private boolean isCurrentUserUnset() {
        return Boolean.TRUE.equals(jdbcClient.sql("SELECT app_current_user_id() IS NULL")
                .query(Boolean.class)
                .single());
    }
}
