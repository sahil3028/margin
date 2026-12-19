package dev.margin.ai;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import dev.margin.ai.AiGatewayDtos.MentorReviewRequest;
import dev.margin.ai.AiGatewayDtos.RagSearchRequest;
import dev.margin.ai.AiGatewayDtos.StudentHelperRequest;
import dev.margin.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class AiGatewayController {

    private final CurrentUser currentUser;
    private final AiGatewayService gatewayService;
    private final AiGatewayClient gatewayClient;

    public AiGatewayController(CurrentUser currentUser,
                               AiGatewayService gatewayService,
                               AiGatewayClient gatewayClient) {
        this.currentUser = currentUser;
        this.gatewayService = gatewayService;
        this.gatewayClient = gatewayClient;
    }

    @PostMapping(value = "/api/v1/threads/{threadId}/ai/mentor-review/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> mentorReview(
            @PathVariable UUID threadId,
            @Valid @RequestBody MentorReviewRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        UUID userId = currentUser.id();
        W3cTraceContext trace = prepareTrace(servletRequest, servletResponse);
        AiGatewayService.AuthorizedThread thread = gatewayService.authorizeMentor(userId, threadId);
        AiGatewayCall call = gatewayClient.admit(userId, trace, servletResponse);
        SseEmitter emitter = gatewayClient.stream(
                "/internal/v1/ai/mentor-review/stream",
                Map.of(
                        "repoId", thread.repoId().toString(),
                        "threadId", threadId.toString(),
                        "actorUserId", userId.toString(),
                        "prompt", request.prompt().strip(),
                        "includeImages", request.includeImages(),
                        "saveDraft", request.saveDraft()),
                call);
        return ResponseEntity.ok()
                .headers(call.responseHeaders())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    @PostMapping(value = "/api/v1/threads/{threadId}/ai/student-helper/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> studentHelper(
            @PathVariable UUID threadId,
            @Valid @RequestBody StudentHelperRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        UUID userId = currentUser.id();
        W3cTraceContext trace = prepareTrace(servletRequest, servletResponse);
        AiGatewayService.AuthorizedThread thread = gatewayService.authorizeStudent(userId, threadId);
        AiGatewayCall call = gatewayClient.admit(userId, trace, servletResponse);
        SseEmitter emitter = gatewayClient.stream(
                "/internal/v1/ai/student-helper/stream",
                Map.of(
                        "repoId", thread.repoId().toString(),
                        "threadId", threadId.toString(),
                        "actorUserId", userId.toString(),
                        "question", request.question().strip(),
                        "persistReply", request.persistReply()),
                call);
        return ResponseEntity.ok()
                .headers(call.responseHeaders())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    @PostMapping(value = "/api/v1/repos/{repoId}/rag/search", produces = MediaType.APPLICATION_JSON_VALUE)
    public CompletableFuture<ResponseEntity<?>> ragSearch(
            @PathVariable UUID repoId,
            @Valid @RequestBody RagSearchRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        UUID userId = currentUser.id();
        W3cTraceContext trace = prepareTrace(servletRequest, servletResponse);
        AiGatewayService.AuthorizedRepository repository = gatewayService.authorizeRepository(userId, repoId);
        AiGatewayCall call = gatewayClient.admit(userId, trace, servletResponse);
        int topK = Math.clamp(request.topK() == null ? 6 : request.topK(), 1, 20);
        return gatewayClient.postJson(
                "/internal/v1/rag/search",
                Map.of(
                        "repoId", repoId.toString(),
                        "actorUserId", userId.toString(),
                        "mode", repository.mode(),
                        "studentAiMode", repository.studentAiMode().name(),
                        "query", request.query().strip(),
                        "searchStrategy", request.searchStrategy() == null ? "hybrid" : request.searchStrategy(),
                        "topK", topK),
                servletRequest.getRequestURI(),
                call,
                "STUDENT".equals(repository.mode()));
    }

    private W3cTraceContext prepareTrace(HttpServletRequest request, HttpServletResponse response) {
        W3cTraceContext trace = gatewayClient.traceContext(request.getHeader("traceparent"));
        response.setHeader("X-Trace-Id", trace.traceId());
        return trace;
    }
}
