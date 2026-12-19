package dev.margin.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
@Testcontainers
class RlsIsolationIntegrationTest {

    private static final String DATABASE = "margin";
    private static final String BOOTSTRAP_USER = "margin_bootstrap";
    private static final String BOOTSTRAP_PASSWORD = "bootstrap-test-password";
    private static final String MIGRATOR_PASSWORD = "migrator-test-password";
    private static final String APP_PASSWORD = "app-test-password";

    private static final UUID MENTOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID STUDENT_A_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID STUDENT_B_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID OUTSIDER_ID = UUID.fromString("00000000-0000-0000-0000-000000000004");
    private static final UUID REPO_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID THREAD_A_ID = UUID.fromString("20000000-0000-0000-0000-000000000001");
    private static final UUID THREAD_B_ID = UUID.fromString("20000000-0000-0000-0000-000000000002");

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:1.0.0-pg18"))
            .withDatabaseName(DATABASE)
            .withUsername(BOOTSTRAP_USER)
            .withPassword(BOOTSTRAP_PASSWORD)
            .withInitScript("db/test-init.sql");

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RlsTransactionRunner rlsTransactionRunner;

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "?prepareThreshold=0");
        registry.add("spring.datasource.username", () -> "margin_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "margin_migrator");
        registry.add("spring.flyway.password", () -> MIGRATOR_PASSWORD);
    }

    private static void seedTenantFixtures() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), BOOTSTRAP_USER, BOOTSTRAP_PASSWORD)) {
            connection.setAutoCommit(false);
            insertUsers(connection);
            insertRepositoryAndMemberships(connection);
            insertThreadsAndMessages(connection);
            insertDocumentsAndChunks(connection);
            connection.commit();
        }
    }

    @Test
    void enforcesFailClosedTenantAndRagIsolationAndExecutesHybridSearch() throws SQLException {
        seedTenantFixtures();
        assertRuntimeRoleAndMigrationOwnership();
        assertNoContextIsFailClosed();
        assertStudentAIsolation();
        assertOutsiderIsolation();
        assertStudentRagVisibility();
        assertMentorVisibility();
        assertHybridQueryExecutesUnderRls();
    }

    private void assertRuntimeRoleAndMigrationOwnership() {
        assertThat(jdbcClient.sql("SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user")
                .query(Boolean.class)
                .single()).isFalse();
        assertThat(jdbcClient.sql("SELECT tableowner FROM pg_tables WHERE schemaname = 'public' AND tablename = 'threads'")
                .query(String.class)
                .single()).isEqualTo("margin_migrator");
        assertThat(jdbcClient.sql("SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = 'threads'::regclass")
                .query(Boolean.class)
                .single()).isTrue();
    }

    private void assertNoContextIsFailClosed() {
        assertThat(count("threads")).isZero();
        assertThat(count("messages")).isZero();
        assertThat(count("repo_documents")).isZero();
        assertThat(count("document_chunks")).isZero();

        assertThat(rlsTransactionRunner.runAsAnonymous(() -> count("threads"))).isZero();
    }

    private void assertStudentAIsolation() {
        rlsTransactionRunner.runAsUser(STUDENT_A_ID, () -> {
            assertThat(count("threads")).isEqualTo(1);
            assertThat(countBy("threads", "student_id", STUDENT_B_ID)).isZero();
            assertThat(count("messages")).isEqualTo(1);
            assertThat(countBy("messages", "sender_type", "AI_MENTOR_DRAFT")).isZero();
            return null;
        });
    }

    private void assertOutsiderIsolation() {
        rlsTransactionRunner.runAsUser(OUTSIDER_ID, () -> {
            assertThat(count("threads")).isZero();
            assertThat(count("messages")).isZero();
            assertThat(count("repo_documents")).isZero();
            assertThat(count("document_chunks")).isZero();
            return null;
        });
    }

    private void assertStudentRagVisibility() {
        rlsTransactionRunner.runAsUser(STUDENT_A_ID, () -> {
            assertThat(count("document_chunks")).isEqualTo(1);
            assertThat(countBy("document_chunks", "visibility", "SOLUTION")).isZero();
            return null;
        });

        rlsTransactionRunner.runAsStudentRagContext(STUDENT_A_ID, () -> {
            assertThat(count("document_chunks")).isEqualTo(2);
            assertThat(countBy("document_chunks", "visibility", "SOLUTION")).isZero();
            return null;
        });
    }

    private void assertMentorVisibility() {
        rlsTransactionRunner.runAsUser(MENTOR_ID, () -> {
            assertThat(count("threads")).isEqualTo(2);
            assertThat(count("messages")).isEqualTo(3);
            assertThat(countBy("messages", "sender_type", "AI_MENTOR_DRAFT")).isEqualTo(1);
            assertThat(count("document_chunks")).isEqualTo(3);
            assertThat(countBy("document_chunks", "visibility", "SOLUTION")).isEqualTo(1);
            return null;
        });
    }

    private void assertHybridQueryExecutesUnderRls() {
        rlsTransactionRunner.runAsStudentRagContext(STUDENT_A_ID, () -> {
            String query = """
                    SELECT content,
                           embedding <=> CAST(:embedding AS halfvec(384)) AS cosine_distance,
                           ts_rank(search_vector, plainto_tsquery('english', :terms)) AS text_rank
                    FROM document_chunks
                    WHERE repo_id = :repoId
                      AND (search_vector @@ plainto_tsquery('english', :terms)
                           OR content ILIKE '%' || :terms || '%')
                    ORDER BY embedding <=> CAST(:embedding AS halfvec(384))
                    LIMIT 10
                    """;
            List<SearchRow> rows = jdbcClient.sql(query)
                    .param("embedding", embeddingLiteral())
                    .param("terms", "algebra concept")
                    .param("repoId", REPO_ID)
                    .query((rs, rowNum) -> new SearchRow(
                            rs.getString("content"), rs.getDouble("cosine_distance"), rs.getFloat("text_rank")))
                    .list();

            assertThat(rows).isNotEmpty();
            assertThat(rows).allSatisfy(row -> assertThat(row.content()).doesNotContain("solution"));
            assertThat(rows).allSatisfy(row -> assertThat(row.cosineDistance()).isNotNegative());
            return null;
        });
    }

    private int count(String table) {
        return jdbcClient.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }

    private int countBy(String table, String column, Object value) {
        return jdbcClient.sql("SELECT count(*) FROM " + table + " WHERE " + column + " = :value")
                .param("value", value)
                .query(Integer.class)
                .single();
    }

    private static void insertUsers(Connection connection) throws SQLException {
        String sql = "INSERT INTO users (id, email, display_name) VALUES (?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            insertUser(statement, MENTOR_ID, "mentor@example.test", "Mentor");
            insertUser(statement, STUDENT_A_ID, "student-a@example.test", "Student A");
            insertUser(statement, STUDENT_B_ID, "student-b@example.test", "Student B");
            insertUser(statement, OUTSIDER_ID, "outsider@example.test", "Outsider");
        }
    }

    private static void insertUser(PreparedStatement statement, UUID id, String email, String displayName)
            throws SQLException {
        statement.setObject(1, id);
        statement.setString(2, email);
        statement.setString(3, displayName);
        statement.executeUpdate();
    }

    private static void insertRepositoryAndMemberships(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO repositories (id, owner_id, slug, title, task_prompt, student_ai_mode)
                VALUES (?, ?, 'algebra-review', 'Algebra review', 'Explain the method', 'SOCRATIC_HINTS')
                """)) {
            statement.setObject(1, REPO_ID);
            statement.setObject(2, MENTOR_ID);
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO repo_memberships (repo_id, user_id, role) VALUES (?, ?, ?)")) {
            insertMembership(statement, MENTOR_ID, "OWNER");
            insertMembership(statement, STUDENT_A_ID, "SUBMITTER");
            insertMembership(statement, STUDENT_B_ID, "SUBMITTER");
        }
    }

    private static void insertMembership(PreparedStatement statement, UUID userId, String role) throws SQLException {
        statement.setObject(1, REPO_ID);
        statement.setObject(2, userId);
        statement.setString(3, role);
        statement.executeUpdate();
    }

    private static void insertThreadsAndMessages(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO threads (id, repo_id, student_id, title)
                VALUES (?, ?, ?, ?)
                """)) {
            insertThread(statement, THREAD_A_ID, STUDENT_A_ID, "Student A submission");
            insertThread(statement, THREAD_B_ID, STUDENT_B_ID, "Student B submission");
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO messages (thread_id, sender_id, sender_type, body)
                VALUES (?, ?, ?, ?)
                """)) {
            insertMessage(statement, THREAD_A_ID, STUDENT_A_ID, "USER", "My algebra work");
            insertMessage(statement, THREAD_A_ID, null, "AI_MENTOR_DRAFT", "Private mentor draft");
            insertMessage(statement, THREAD_B_ID, STUDENT_B_ID, "USER", "Another student's work");
        }
    }

    private static void insertThread(PreparedStatement statement, UUID id, UUID studentId, String title)
            throws SQLException {
        statement.setObject(1, id);
        statement.setObject(2, REPO_ID);
        statement.setObject(3, studentId);
        statement.setString(4, title);
        statement.executeUpdate();
    }

    private static void insertMessage(PreparedStatement statement, UUID threadId, UUID senderId,
                                      String senderType, String body) throws SQLException {
        statement.setObject(1, threadId);
        statement.setObject(2, senderId);
        statement.setString(3, senderType);
        statement.setString(4, body);
        statement.executeUpdate();
    }

    private static void insertDocumentsAndChunks(Connection connection) throws SQLException {
        UUID safeDocumentId = UUID.fromString("30000000-0000-0000-0000-000000000001");
        UUID rubricDocumentId = UUID.fromString("30000000-0000-0000-0000-000000000002");
        UUID solutionDocumentId = UUID.fromString("30000000-0000-0000-0000-000000000003");

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO repo_documents
                    (id, repo_id, uploaded_by, object_key, original_filename, content_type,
                     byte_size, sha256_hex, visibility, ingestion_status)
                VALUES (?, ?, ?, ?, ?, 'text/plain', 64, ?, ?, 'READY')
                """)) {
            insertDocument(statement, safeDocumentId, "safe.txt", "a".repeat(64), "STUDENT_SAFE");
            insertDocument(statement, rubricDocumentId, "rubric.txt", "b".repeat(64), "RUBRIC");
            insertDocument(statement, solutionDocumentId, "solution.txt", "c".repeat(64), "SOLUTION");
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO document_chunks
                    (document_id, repo_id, visibility, chunk_index, page_number, content, token_count, embedding)
                VALUES (?, ?, ?, 0, 1, ?, 4, CAST(? AS halfvec(384)))
                """)) {
            insertChunk(statement, safeDocumentId, "STUDENT_SAFE", "safe algebra concept", embeddingLiteral());
            insertChunk(statement, rubricDocumentId, "RUBRIC", "rubric algebra concept", embeddingLiteral());
            insertChunk(statement, solutionDocumentId, "SOLUTION", "solution algebra concept", embeddingLiteral());
        }
    }

    private static void insertDocument(PreparedStatement statement, UUID id, String filename,
                                       String hash, String visibility) throws SQLException {
        statement.setObject(1, id);
        statement.setObject(2, REPO_ID);
        statement.setObject(3, MENTOR_ID);
        statement.setString(4, "repositories/" + REPO_ID + "/" + filename);
        statement.setString(5, filename);
        statement.setString(6, hash);
        statement.setString(7, visibility);
        statement.executeUpdate();
    }

    private static void insertChunk(PreparedStatement statement, UUID documentId, String visibility,
                                    String content, String embedding) throws SQLException {
        statement.setObject(1, documentId);
        statement.setObject(2, REPO_ID);
        statement.setString(3, visibility);
        statement.setString(4, content);
        statement.setString(5, embedding);
        statement.executeUpdate();
    }

    private static String embeddingLiteral() {
        return "[" + IntStream.range(0, 384)
                .mapToObj(index -> index == 0 ? "1" : "0")
                .collect(Collectors.joining(",")) + "]";
    }

    private record SearchRow(String content, double cosineDistance, float textRank) {
    }
}
