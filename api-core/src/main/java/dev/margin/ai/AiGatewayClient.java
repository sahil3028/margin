package dev.margin.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import dev.margin.api.ApiProblemException;
import dev.margin.ratelimit.AiRateLimiter;
import dev.margin.ratelimit.RateLimitDecision;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** HTTP transport, admission control, and event-stream proxy for the private AI worker. */
@Service
public class AiGatewayClient {

    private static final String UNAVAILABLE_DETAIL =
            "AI assistant is temporarily unavailable; core review workspace remains operational";
    private static final String GENERIC_UPSTREAM_ERROR = "The AI assistant could not complete this request.";

    private final AiGatewayProperties properties;
    private final AiRateLimiter rateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private final ObjectMapper objectMapper;
    private final Tracer tracer;

    public AiGatewayClient(AiGatewayProperties properties,
                           AiRateLimiter rateLimiter,
                           CircuitBreakerRegistry registry,
                           HttpClient httpClient,
                           @Qualifier("aiGatewayVirtualExecutor") ExecutorService executor,
                           ObjectMapper objectMapper,
                           Tracer tracer) {
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.circuitBreaker = registry.circuitBreaker("ai-worker");
        this.httpClient = httpClient;
        this.executor = executor;
        this.objectMapper = objectMapper;
        this.tracer = tracer;
    }

    public W3cTraceContext traceContext(String incomingTraceparent) {
        Span currentSpan = tracer.currentSpan();
        if (currentSpan != null && !currentSpan.isNoop()) {
            io.micrometer.tracing.TraceContext context = currentSpan.context();
            W3cTraceContext active = W3cTraceContext.fromSpan(
                    context.traceId(), context.spanId(), Boolean.TRUE.equals(context.sampled()));
            if (active != null) {
                return active;
            }
        }
        return W3cTraceContext.from(incomingTraceparent);
    }

    /** Rate limiting precedes circuit-breaker permission and any HTTP work. */
    public AiGatewayCall admit(java.util.UUID userId,
                               W3cTraceContext trace,
                               HttpServletResponse servletResponse) {
        RateLimitDecision decision = rateLimiter.acquire(userId);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-RateLimit-Limit", Integer.toString(decision.limit()));
        headers.set("X-RateLimit-Remaining", Integer.toString(decision.remaining()));
        headers.set("X-Trace-Id", trace.traceId());
        copyHeaders(headers, servletResponse);

        if (!decision.allowed()) {
            long retryAfter = Math.max(1, decision.retryAfterSeconds());
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
            servletResponse.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
            throw new ApiProblemException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too Many Requests", "The AI request limit has been reached.");
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            throw ApiProblemException.serviceUnavailable(UNAVAILABLE_DETAIL);
        }
        return new AiGatewayCall(circuitBreaker, decision, trace, headers);
    }

    public CompletableFuture<ResponseEntity<?>> postJson(
            String path,
            Map<String, Object> payload,
            String requestPath,
            AiGatewayCall call,
            boolean studentProjection) {
        HttpRequest request;
        try {
            request = buildRequest(path, payload, call);
        } catch (RuntimeException exception) {
            call.releasePermission();
            throw exception;
        }

        try {
            return CompletableFuture.supplyAsync(
                    () -> sendJson(request, requestPath, call, studentProjection), executor);
        } catch (RuntimeException exception) {
            call.releasePermission();
            throw ApiProblemException.serviceUnavailable(UNAVAILABLE_DETAIL);
        }
    }

    public SseEmitter stream(String path, Map<String, Object> payload, AiGatewayCall call) {
        HttpRequest request;
        try {
            request = buildRequest(path, payload, call);
        } catch (RuntimeException exception) {
            call.releasePermission();
            throw exception;
        }

        SseEmitter emitter = new SseEmitter((long) properties.streamTimeoutMs());
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<InputStream> upstreamBody = new AtomicReference<>();
        AtomicReference<Future<?>> task = new AtomicReference<>();
        Runnable cancel = () -> {
            cancelled.set(true);
            boolean permissionReleased = call.releasePermission();
            Future<?> currentTask = task.get();
            if (permissionReleased && currentTask != null) {
                currentTask.cancel(true);
            }
            closeQuietly(upstreamBody.getAndSet(null));
        };
        emitter.onTimeout(cancel);
        emitter.onError(ignored -> cancel.run());
        emitter.onCompletion(() -> {
            if (!call.isResolved()) {
                cancel.run();
            }
        });

        try {
            Future<?> streamTask = executor.submit(
                    () -> proxyStream(request, emitter, call, cancelled, upstreamBody));
            task.set(streamTask);
            if (cancelled.get()) {
                streamTask.cancel(true);
            }
        } catch (RuntimeException exception) {
            call.releasePermission();
            throw ApiProblemException.serviceUnavailable(UNAVAILABLE_DETAIL);
        }
        return emitter;
    }

    private ResponseEntity<?> sendJson(
            HttpRequest request, String requestPath, AiGatewayCall call, boolean studentProjection) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (isAvailabilityFailure(status)) {
                call.onError(new UpstreamStatusException(status));
                return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                        UNAVAILABLE_DETAIL, requestPath, call.responseHeaders());
            }
            if (status < 200 || status >= 300) {
                call.onSuccess();
                return problem(clientProblemStatus(status), clientProblemTitle(status),
                        clientProblemDetail(status), requestPath, call.responseHeaders());
            }

            try {
                JsonNode body = objectMapper.readTree(response.body());
                if (studentProjection) {
                    redactNonStudentSafeChunks(body);
                }
                call.onSuccess();
                return ResponseEntity.status(status)
                        .headers(call.responseHeaders())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body);
            } catch (JacksonException exception) {
                call.onError(exception);
                return problem(HttpStatus.BAD_GATEWAY, "Bad Gateway",
                        "The AI worker returned an invalid response.", requestPath, call.responseHeaders());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            call.releasePermission();
            return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                    UNAVAILABLE_DETAIL, requestPath, call.responseHeaders());
        } catch (IOException | RuntimeException exception) {
            call.onError(exception);
            return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                    UNAVAILABLE_DETAIL, requestPath, call.responseHeaders());
        }
    }

    private void redactNonStudentSafeChunks(JsonNode response) {
        if (!(response instanceof tools.jackson.databind.node.ObjectNode objectNode)) {
            return;
        }
        JsonNode chunks = objectNode.get("chunks");
        if (!(chunks instanceof tools.jackson.databind.node.ArrayNode arrayNode)) {
            return;
        }
        tools.jackson.databind.node.ArrayNode studentSafe = objectMapper.createArrayNode();
        for (JsonNode chunk : arrayNode) {
            JsonNode visibility = chunk.get("visibility");
            if (visibility != null && "STUDENT_SAFE".equals(visibility.asString())) {
                studentSafe.add(chunk);
            }
        }
        objectNode.set("chunks", studentSafe);
    }

    private void proxyStream(HttpRequest request,
                             SseEmitter emitter,
                             AiGatewayCall call,
                             AtomicBoolean cancelled,
                             AtomicReference<InputStream> upstreamBody) {
        try {
            HttpResponse<InputStream> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofInputStream());
            InputStream body = response.body();
            upstreamBody.set(body);
            if (cancelled.get()) {
                closeQuietly(upstreamBody.getAndSet(null));
                call.releasePermission();
                return;
            }
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                closeQuietly(upstreamBody.getAndSet(null));
                if (isAvailabilityFailure(status)) {
                    call.onError(new UpstreamStatusException(status));
                } else {
                    call.onSuccess();
                }
                sendStreamFailure(emitter, status);
                return;
            }

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                proxyEventFrames(reader, emitter);
            } finally {
                upstreamBody.compareAndSet(body, null);
            }
            if (!cancelled.get()) {
                call.onSuccess();
                emitter.complete();
            } else {
                call.releasePermission();
            }
        } catch (ClientDisconnectedException exception) {
            cancelled.set(true);
            call.releasePermission();
            closeQuietly(upstreamBody.getAndSet(null));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            call.releasePermission();
            closeQuietly(upstreamBody.getAndSet(null));
            if (!cancelled.get()) {
                sendStreamFailure(emitter, 503);
            }
        } catch (IOException | RuntimeException exception) {
            closeQuietly(upstreamBody.getAndSet(null));
            if (!cancelled.get()) {
                call.onError(exception);
                sendStreamFailure(emitter, 503);
            } else {
                call.releasePermission();
            }
        }
    }

    private void proxyEventFrames(BufferedReader reader, SseEmitter emitter) throws IOException {
        String event = null;
        String id = null;
        Long retry = null;
        String comment = null;
        List<String> data = new ArrayList<>();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                sendFrame(emitter, event, id, retry, comment, data);
                event = null;
                id = null;
                retry = null;
                comment = null;
                data = new ArrayList<>();
                continue;
            }
            if (line.startsWith(":")) {
                comment = line.substring(1).stripLeading();
                continue;
            }
            int delimiter = line.indexOf(':');
            String field = delimiter < 0 ? line : line.substring(0, delimiter);
            String value = delimiter < 0 ? "" : line.substring(delimiter + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            switch (field) {
                case "event" -> event = value;
                case "id" -> {
                    if (!value.contains("\u0000")) {
                        id = value;
                    }
                }
                case "retry" -> {
                    try {
                        retry = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                        // Invalid retry fields are ignored as required by the SSE framing rules.
                    }
                }
                case "data" -> data.add(value);
                default -> {
                    // Unknown SSE fields are ignored.
                }
            }
        }
        sendFrame(emitter, event, id, retry, comment, data);
    }

    private static void sendFrame(SseEmitter emitter,
                                  String event,
                                  String id,
                                  Long retry,
                                  String comment,
                                  List<String> data) throws ClientDisconnectedException {
        if (event == null && id == null && retry == null && comment == null && data.isEmpty()) {
            return;
        }
        SseEmitter.SseEventBuilder builder = SseEmitter.event();
        if (event != null) {
            builder.name(event);
        }
        if (id != null) {
            builder.id(id);
        }
        if (retry != null) {
            builder.reconnectTime(retry);
        }
        if (comment != null) {
            builder.comment(comment);
        }
        if (!data.isEmpty()) {
            builder.data(String.join("\n", data), MediaType.TEXT_PLAIN);
        }
        try {
            emitter.send(builder);
        } catch (IOException | IllegalStateException exception) {
            throw new ClientDisconnectedException(exception);
        }
    }

    private HttpRequest buildRequest(String path, Map<String, Object> payload, AiGatewayCall call) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JacksonException exception) {
            throw new IllegalStateException("The AI request could not be serialized.", exception);
        }
        URI uri = properties.baseUrl().resolve(path);
        return HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(properties.streamTimeoutMs()))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE + ", " + MediaType.TEXT_EVENT_STREAM_VALUE)
                .header("X-Internal-Secret", properties.internalSecret())
                .header("traceparent", call.trace().traceparent())
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
    }

    private static boolean isAvailabilityFailure(int status) {
        return status == 429 || status >= 500;
    }

    private ResponseEntity<ProblemDetail> problem(HttpStatus status,
                                                  String title,
                                                  String detail,
                                                  String requestPath,
                                                  HttpHeaders headers) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setInstance(URI.create(requestPath));
        return ResponseEntity.status(status)
                .headers(headers)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static HttpStatus clientProblemStatus(int upstreamStatus) {
        return switch (upstreamStatus) {
            case 400, 422 -> HttpStatus.BAD_REQUEST;
            case 403 -> HttpStatus.FORBIDDEN;
            case 404 -> HttpStatus.NOT_FOUND;
            case 409 -> HttpStatus.CONFLICT;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    private static String clientProblemTitle(int upstreamStatus) {
        return clientProblemStatus(upstreamStatus).getReasonPhrase();
    }

    private static String clientProblemDetail(int upstreamStatus) {
        return switch (upstreamStatus) {
            case 400, 422 -> "The AI request is invalid.";
            case 403 -> "The AI request is not permitted.";
            case 404 -> "The requested AI resource was not found.";
            case 409 -> "The AI request conflicts with the current repository policy.";
            default -> GENERIC_UPSTREAM_ERROR;
        };
    }

    private static void sendStreamFailure(SseEmitter emitter, int status) {
        try {
            emitter.send(SseEmitter.event().name("error").data(Map.of(
                    "status", status,
                    "detail", GENERIC_UPSTREAM_ERROR)));
            emitter.send(SseEmitter.event().name("done").data(Map.of("ok", false)));
            emitter.complete();
        } catch (IOException | IllegalStateException ignored) {
            emitter.completeWithError(ignored);
        }
    }

    private static void copyHeaders(HttpHeaders headers, HttpServletResponse response) {
        headers.forEach((name, values) -> values.forEach(value -> response.setHeader(name, value)));
    }

    private static void closeQuietly(InputStream input) {
        if (input != null) {
            try {
                input.close();
            } catch (IOException ignored) {
                // The stream is already being abandoned; close errors do not affect circuit health.
            }
        }
    }

    private static final class UpstreamStatusException extends IOException {
        private UpstreamStatusException(int status) {
            super("The AI worker returned HTTP " + status + ".");
        }
    }

    private static final class ClientDisconnectedException extends IOException {
        private ClientDisconnectedException(Exception cause) {
            super("The SSE client disconnected.", cause);
        }
    }
}
