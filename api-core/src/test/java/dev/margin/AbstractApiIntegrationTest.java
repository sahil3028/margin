package dev.margin;

import java.net.URI;
import java.time.Duration;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/** Shared Testcontainers singleton so the API integration suite uses one Postgres instance. */
public abstract class AbstractApiIntegrationTest {

    protected static final String DATABASE = "margin";
    protected static final String BOOTSTRAP_USER = "margin_bootstrap";
    protected static final String BOOTSTRAP_PASSWORD = "bootstrap-test-password";
    protected static final String MIGRATOR_PASSWORD = "migrator-test-password";
    protected static final String APP_PASSWORD = "app-test-password";
    protected static final String TEST_JWT_SECRET =
            "test-only-jwt-secret-0123456789abcdef0123456789abcdef0123456789";
    protected static final String S3_BUCKET = "margin-uploads";
    protected static final String S3_ACCESS_KEY = "margin-test-access-key";
    protected static final String S3_SECRET_KEY = "margin-test-secret-key-0123456789";

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:1.0.0-pg18"))
            .withDatabaseName(DATABASE)
            .withUsername(BOOTSTRAP_USER)
            .withPassword(BOOTSTRAP_PASSWORD)
            .withInitScript("db/test-init.sql");

    protected static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:8.10-trixie"))
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(60)));

    protected static final GenericContainer<?> RUSTFS = new GenericContainer<>(
            DockerImageName.parse("rustfs/rustfs:1.0.7-glibc"))
            .withEnv("RUSTFS_ACCESS_KEY", S3_ACCESS_KEY)
            .withEnv("RUSTFS_SECRET_KEY", S3_SECRET_KEY)
            .withEnv("RUSTFS_CONSOLE_ENABLE", "false")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/health").forPort(9000).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(90)));

    static {
        POSTGRES.start();
        REDIS.start();
        RUSTFS.start();
        initializeS3Bucket();
    }

    @DynamicPropertySource
    protected static void sharedDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("management.opentelemetry.enabled", () -> false);
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "?prepareThreshold=0");
        registry.add("spring.datasource.username", () -> "margin_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "margin_migrator");
        registry.add("spring.flyway.password", () -> MIGRATOR_PASSWORD);
        registry.add("margin.security.jwt.secret", () -> TEST_JWT_SECRET);
        registry.add("margin.ai.internal-secret", () -> "integration-ai-internal-secret");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("margin.storage.endpoint", AbstractApiIntegrationTest::s3Endpoint);
        registry.add("margin.storage.public-endpoint", AbstractApiIntegrationTest::s3Endpoint);
        registry.add("margin.storage.bucket", () -> S3_BUCKET);
        registry.add("margin.storage.access-key", () -> S3_ACCESS_KEY);
        registry.add("margin.storage.secret-key", () -> S3_SECRET_KEY);
    }

    private static String s3Endpoint() {
        return "http://" + RUSTFS.getHost() + ":" + RUSTFS.getFirstMappedPort();
    }

    private static void initializeS3Bucket() {
        try (S3Client client = S3Client.builder()
                .endpointOverride(URI.create(s3Endpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(S3_ACCESS_KEY, S3_SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(S3_BUCKET).build());
        }
    }
}
