package dev.margin;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Shared Testcontainers singleton so the API integration suite uses one Postgres instance. */
public abstract class AbstractApiIntegrationTest {

    protected static final String DATABASE = "margin";
    protected static final String BOOTSTRAP_USER = "margin_bootstrap";
    protected static final String BOOTSTRAP_PASSWORD = "bootstrap-test-password";
    protected static final String MIGRATOR_PASSWORD = "migrator-test-password";
    protected static final String APP_PASSWORD = "app-test-password";
    protected static final String TEST_JWT_SECRET =
            "test-only-jwt-secret-0123456789abcdef0123456789abcdef0123456789";

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:1.0.0-pg18"))
            .withDatabaseName(DATABASE)
            .withUsername(BOOTSTRAP_USER)
            .withPassword(BOOTSTRAP_PASSWORD)
            .withInitScript("db/test-init.sql");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    protected static void sharedDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "?prepareThreshold=0");
        registry.add("spring.datasource.username", () -> "margin_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "margin_migrator");
        registry.add("spring.flyway.password", () -> MIGRATOR_PASSWORD);
        registry.add("margin.security.jwt.secret", () -> TEST_JWT_SECRET);
    }
}
