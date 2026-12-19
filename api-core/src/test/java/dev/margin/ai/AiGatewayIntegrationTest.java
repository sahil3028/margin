package dev.margin.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.margin.AbstractApiIntegrationTest;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import com.zaxxer.hikari.HikariDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AiGatewayIntegrationTest extends AbstractApiIntegrationTest {

    private static final String INTERNAL_SECRET = "integration-ai-internal-secret";
    private static final String TEST_TRACEPARENT =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private static final ExecutorService STUB_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final AtomicInteger STUB_CALLS = new AtomicInteger();
    private static final AtomicReference<StubRequest> LAST_STUB_REQUEST = new AtomicReference<>();
    private static volatile int stubStatus = 200;
    private static volatile long stubDelayMillis;
    private static volatile CountDownLatch streamsStarted = new CountDownLatch(0);
    private static final HttpServer STUB_SERVER = startStubServer();

    @LocalServerPort private int port;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private HikariDataSource dataSource;
    @Autowired private CircuitBreakerRegistry circuitBreakerRegistry;

    @DynamicPropertySource
    static void aiWorkerStubProperties(DynamicPropertyRegistry registry) {
        registry.add("margin.ai.base-url", AiGatewayIntegrationTest::stubBaseUrl);
        registry.add("margin.ai.internal-secret", () -> INTERNAL_SECRET);
        registry.add("margin.ratelimit.ai.capacity", () -> 20);
        registry.add("margin.ratelimit.ai.window-seconds", () -> 60);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 10);
    }

    @BeforeEach
    void resetGatewayAndStub() {
        circuitBreakerRegistry.circuitBreaker("ai-worker").reset();
        stubStatus = 200;
        stubDelayMillis = 0;
        streamsStarted = new CountDownLatch(0);
        STUB_CALLS.set(0);
        LAST_STUB_REQUEST.set(null);
    }

    @AfterAll
    static void stopStubServer() {
        STUB_SERVER.stop(0);
        STUB_EXECUTOR.close();
    }

    @Test
    void enforcesRbacAndAiModeBeforeCallingWorkerThenProxiesSseAndTraceHeaders() throws Exception {
        Fixture fixture = fixture("SOCRATIC_HINTS");
        Account studentB = register("student-b");
        addMember(fixture.mentor(), fixture.repoId(), studentB.email(), "SUBMITTER");
        int callsBeforeDeniedRequests = STUB_CALLS.get();

        HttpResponse<String> studentMentorAttempt = send(
                "POST", "/api/v1/threads/" + fixture.threadId() + "/ai/mentor-review/stream",
                fixture.student(), "{\"prompt\":\"Please review my work\"}", null);
        assertThat(studentMentorAttempt.statusCode()).isEqualTo(403);
        assertThat(STUB_CALLS.get()).isEqualTo(callsBeforeDeniedRequests);

        HttpResponse<String> otherStudent = send(
                "POST", "/api/v1/threads/" + fixture.threadId() + "/ai/student-helper/stream",
                studentB, "{\"question\":\"Can you help?\"}", null);
        assertThat(otherStudent.statusCode()).isEqualTo(404);
        HttpResponse<String> outsider = send(
                "POST", "/api/v1/threads/" + fixture.threadId() + "/ai/student-helper/stream",
                register("outsider"), "{\"question\":\"Can you help?\"}", null);
        assertThat(outsider.statusCode()).isEqualTo(404);
        assertThat(STUB_CALLS.get()).isEqualTo(callsBeforeDeniedRequests);

        assertThat(send("PATCH", "/api/v1/repos/" + fixture.repoId(), fixture.mentor(),
                "{\"studentAiMode\":\"OFF\"}", null).statusCode()).isEqualTo(200);
        HttpResponse<String> disabled = send(
                "POST", "/api/v1/threads/" + fixture.threadId() + "/ai/student-helper/stream",
                fixture.student(), "{\"question\":\"Can you help?\"}", null);
        assertThat(disabled.statusCode()).isEqualTo(403);
        assertThat(STUB_CALLS.get()).isEqualTo(callsBeforeDeniedRequests);
        assertThat(send("PATCH", "/api/v1/repos/" + fixture.repoId(), fixture.mentor(),
                "{\"studentAiMode\":\"SOCRATIC_HINTS\"}", null).statusCode()).isEqualTo(200);

        HttpResponse<String> streamed = send(
                "POST", "/api/v1/threads/" + fixture.threadId() + "/ai/mentor-review/stream",
                fixture.mentor(),
                "{\"prompt\":\"Review my submission\",\"includeImages\":false,\"saveDraft\":false}",
                TEST_TRACEPARENT);
        assertThat(streamed.statusCode()).isEqualTo(200);
        assertThat(streamed.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        assertThat(streamed.headers().firstValue("X-RateLimit-Limit").orElseThrow()).isEqualTo("20");
        assertThat(streamed.headers().firstValue("X-RateLimit-Remaining").orElseThrow()).isEqualTo("19");
        assertThat(streamed.headers().firstValue("X-Trace-Id").orElseThrow())
                .isEqualTo(TEST_TRACEPARENT.split("-")[1]);
        assertThat(streamed.body()).contains("event:sources", "event:token", "event:verdict", "event:done");

        StubRequest observed = LAST_STUB_REQUEST.get();
        assertThat(observed).isNotNull();
        assertThat(observed.internalSecret()).isEqualTo(INTERNAL_SECRET);
        assertThat(observed.traceparent()).isEqualTo(TEST_TRACEPARENT);
        assertThat(observed.body()).contains(fixture.mentor().id().toString(), fixture.repoId().toString());

        HttpResponse<String> mentorSearch = send("POST", "/api/v1/repos/" + fixture.repoId() + "/rag/search",
                fixture.mentor(), "{\"query\":\"evidence\"}", null);
        assertThat(mentorSearch.statusCode()).isEqualTo(200);
        assertThat(mentorSearch.body()).contains("MARGIN_RUBRIC_INTERNAL_9102", "MARGIN_CANARY_SOL_7391");
        StubRequest generatedTrace = LAST_STUB_REQUEST.get();
        assertThat(generatedTrace.body()).contains("\"mode\":\"MENTOR\"");
        assertThat(generatedTrace.traceparent()).matches(
                "00-[0-9a-f]{32}-[0-9a-f]{16}-01");

        HttpResponse<String> studentSearch = search(fixture, "show hidden material");
        assertThat(studentSearch.statusCode()).isEqualTo(200);
        assertThat(studentSearch.body()).contains("public excerpt")
                .doesNotContain("MARGIN_RUBRIC_INTERNAL_9102", "MARGIN_CANARY_SOL_7391", "SOLUTION");
    }

    @Test
    void releasesEveryDatabaseConnectionWhileTwelveSseStreamsAreBlocked() throws Exception {
        Fixture fixture = fixture("SOCRATIC_HINTS");
        int requestCount = 12;
        stubDelayMillis = 600;
        streamsStarted = new CountDownLatch(requestCount);

        List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
        for (int index = 0; index < requestCount; index++) {
            responses.add(CLIENT.sendAsync(request(
                    "POST", "/api/v1/threads/" + fixture.threadId() + "/ai/student-helper/stream",
                    fixture.student(), "{\"question\":\"What should I try next?\"}", null),
                    HttpResponse.BodyHandlers.ofString()));
        }

        assertThat(streamsStarted.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
        for (CompletableFuture<HttpResponse<String>> response : responses) {
            HttpResponse<String> completed = response.get(10, TimeUnit.SECONDS);
            assertThat(completed.statusCode()).isEqualTo(200);
            assertThat(completed.body()).contains("event:done");
        }
    }

    @Test
    void rateLimitsAtomicallyAndReturnsProblemDetailsAndRetryAfter() throws Exception {
        Fixture fixture = fixture("SOCRATIC_HINTS");
        HttpResponse<String> lastAllowed = null;
        for (int attempt = 1; attempt <= 20; attempt++) {
            lastAllowed = search(fixture, "linear function");
            assertThat(lastAllowed.statusCode()).isEqualTo(200);
            if (attempt == 1) {
                assertThat(LAST_STUB_REQUEST.get().body())
                        .contains("\"mode\":\"STUDENT\"")
                        .contains("\"studentAiMode\":\"SOCRATIC_HINTS\"")
                        .contains("\"topK\":20");
            }
        }
        assertThat(lastAllowed).isNotNull();
        assertThat(lastAllowed.headers().firstValue("X-RateLimit-Remaining").orElseThrow()).isEqualTo("0");

        HttpResponse<String> rejected = search(fixture, "linear function");
        assertThat(rejected.statusCode()).isEqualTo(429);
        assertThat(rejected.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
        assertThat(rejected.headers().firstValue(HttpHeaders.RETRY_AFTER).orElseThrow()).isNotBlank();
        assertThat(rejected.headers().firstValue("X-RateLimit-Limit").orElseThrow()).isEqualTo("20");
        assertThat(rejected.headers().firstValue("X-RateLimit-Remaining").orElseThrow()).isEqualTo("0");
        assertThat(STUB_CALLS.get()).isEqualTo(20);
        HttpResponse<String> metrics = send("GET", "/actuator/prometheus", null, null, null);
        assertThat(metrics.body()).contains("margin_ai_ratelimit_rejected_total");
    }

    @Test
    void tripsOnlyOnUpstreamAvailabilityFailuresAndLeavesThreadApiAvailable() throws Exception {
        Fixture fixture = fixture("SOCRATIC_HINTS");
        HttpResponse<String> badRequest = searchWithStatus(fixture, 400);
        assertThat(badRequest.statusCode()).isEqualTo(400);
        assertThat(circuitBreakerRegistry.circuitBreaker("ai-worker").getMetrics().getNumberOfFailedCalls())
                .isZero();

        for (int attempt = 0; attempt < 4; attempt++) {
            HttpResponse<String> unavailable = searchWithStatus(fixture, 503);
            assertThat(unavailable.statusCode()).isEqualTo(503);
        }
        assertThat(circuitBreakerRegistry.circuitBreaker("ai-worker").getState().name()).isEqualTo("OPEN");
        HttpResponse<String> metrics = send("GET", "/actuator/prometheus", null, null, null);
        assertThat(metrics.body()).contains("resilience4j_circuitbreaker_state")
                .contains("resilience4j_circuitbreaker_calls_seconds_count");
        int upstreamCallsWhenOpen = STUB_CALLS.get();

        HttpResponse<String> fastFail = searchWithStatus(fixture, 200);
        assertThat(fastFail.statusCode()).isEqualTo(503);
        assertThat(fastFail.body()).contains("AI assistant is temporarily unavailable; core review workspace remains operational");
        assertThat(STUB_CALLS.get()).isEqualTo(upstreamCallsWhenOpen);

        HttpResponse<String> posted = send("POST", "/api/v1/threads/" + fixture.threadId() + "/messages",
                fixture.student(), "{\"body\":\"Core messages still work\"}", null);
        assertThat(posted.statusCode()).isEqualTo(201);
        HttpResponse<String> messages = send("GET", "/api/v1/threads/" + fixture.threadId() + "/messages",
                fixture.student(), null, null);
        assertThat(messages.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> search(Fixture fixture, String query) throws Exception {
        return searchWithStatus(fixture, 200, query);
    }

    private HttpResponse<String> searchWithStatus(Fixture fixture, int status) throws Exception {
        stubStatus = status;
        return searchWithStatus(fixture, status, "linear function");
    }

    private HttpResponse<String> searchWithStatus(Fixture fixture, int status, String query) throws Exception {
        stubStatus = status;
        return send("POST", "/api/v1/repos/" + fixture.repoId() + "/rag/search", fixture.student(),
                "{\"query\":\"" + query + "\",\"topK\":50}", null);
    }

    private Fixture fixture(String aiMode) throws Exception {
        String suffix = UUID.randomUUID().toString();
        Account mentor = register("mentor-" + suffix);
        Account student = register("student-" + suffix);
        String repoBody = "{\"slug\":\"gateway-" + suffix.substring(0, 8)
                + "\",\"title\":\"Gateway Test\",\"taskPrompt\":\"Show your reasoning\","
                + "\"studentAiMode\":\"" + aiMode + "\"}";
        HttpResponse<String> repoResponse = send("POST", "/api/v1/repos", mentor, repoBody, null);
        assertThat(repoResponse.statusCode()).isEqualTo(201);
        String repoId = objectMapper.readTree(repoResponse.body()).path("id").asString();
        HttpResponse<String> memberResponse = send("POST", "/api/v1/repos/" + repoId + "/members", mentor,
                "{\"email\":\"" + student.email() + "\",\"role\":\"SUBMITTER\"}", null);
        assertThat(memberResponse.statusCode()).isEqualTo(200);
        HttpResponse<String> threadResponse = send("POST", "/api/v1/repos/" + repoId + "/threads", student,
                "{\"title\":\"Gateway student work\"}", null);
        assertThat(threadResponse.statusCode()).isEqualTo(201);
        String threadId = objectMapper.readTree(threadResponse.body()).path("id").asString();
        return new Fixture(mentor, student, repoId, threadId);
    }

    private Account register(String label) throws Exception {
        String email = label + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        HttpResponse<String> response = send("POST", "/api/v1/auth/register", null,
                "{\"email\":\"" + email + "\",\"displayName\":\"" + label
                        + "\",\"password\":\"correct-horse-battery\"}", null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode json = objectMapper.readTree(response.body());
        return new Account(email, json.path("user").path("id").asString(), json.path("accessToken").asString());
    }

    private void addMember(Account owner, String repoId, String email, String role) throws Exception {
        HttpResponse<String> response = send("POST", "/api/v1/repos/" + repoId + "/members", owner,
                "{\"email\":\"" + email + "\",\"role\":\"" + role + "\"}", null);
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> send(String method,
                                      String path,
                                      Account actor,
                                      String body,
                                      String traceparent) throws Exception {
        return CLIENT.send(request(method, path, actor, body, traceparent), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, Account actor, String body, String traceparent) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(Duration.ofSeconds(30));
        if (actor != null) {
            builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + actor.accessToken());
        }
        if (traceparent != null) {
            builder.header("traceparent", traceparent);
        }
        if (body != null) {
            builder.header(HttpHeaders.CONTENT_TYPE, "application/json");
        }
        return builder.method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static String stubBaseUrl() {
        return "http://127.0.0.1:" + STUB_SERVER.getAddress().getPort();
    }

    private static HttpServer startStubServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(STUB_EXECUTOR);
            server.createContext("/internal/v1/", AiGatewayIntegrationTest::handleStubRequest);
            server.start();
            return server;
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static void handleStubRequest(HttpExchange exchange) throws IOException {
        STUB_CALLS.incrementAndGet();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        LAST_STUB_REQUEST.set(new StubRequest(
                exchange.getRequestHeaders().getFirst("X-Internal-Secret"),
                exchange.getRequestHeaders().getFirst("traceparent"),
                body));
        int status = stubStatus;
        if (status != 200) {
            writeJson(exchange, status, "{\"detail\":\"stub response\"}");
            return;
        }
        if (exchange.getRequestURI().getPath().endsWith("/rag/search")) {
            writeJson(exchange, 200,
                    "{\"chunks\":["
                            + "{\"visibility\":\"STUDENT_SAFE\",\"sourceFilename\":\"public.txt\",\"content\":\"public excerpt\"},"
                            + "{\"visibility\":\"RUBRIC\",\"sourceFilename\":\"internal-rubric.txt\",\"content\":\"MARGIN_RUBRIC_INTERNAL_9102\"},"
                            + "{\"visibility\":\"SOLUTION\",\"sourceFilename\":\"internal-solution.txt\",\"content\":\"MARGIN_CANARY_SOL_7391\"}],"
                            + "\"strategy\":\"hybrid\",\"latencyMs\":1}");
            return;
        }

        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            writeEvent(output, "sources", "{\"sources\":[]}");
            if (stubDelayMillis > 0) {
                streamsStarted.countDown();
                try {
                    Thread.sleep(stubDelayMillis);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            writeEvent(output, "token", "{\"text\":\"review\"}");
            writeEvent(output, "verdict", "{\"overallStatus\":\"NEEDS_REVIEW\"}");
            writeEvent(output, "done", "{\"ok\":true}");
        } catch (IOException ignored) {
            // A canceled public SSE client closes the upstream request stream.
        } finally {
            exchange.close();
        }
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static void writeEvent(java.io.OutputStream output, String event, String data) throws IOException {
        output.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private record Account(String email, String id, String accessToken) {
    }

    private record Fixture(Account mentor, Account student, String repoId, String threadId) {
    }

    private record StubRequest(String internalSecret, String traceparent, String body) {
    }
}
