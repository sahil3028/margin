package dev.margin.thread;

import java.util.List;
import java.util.UUID;

import dev.margin.idempotency.IdempotencyService;
import dev.margin.security.CurrentUser;
import dev.margin.thread.ThreadDtos.BatchAiReviewRequest;
import dev.margin.thread.ThreadDtos.CreateMessageRequest;
import dev.margin.thread.ThreadDtos.CreateThreadRequest;
import dev.margin.thread.ThreadDtos.MessagePage;
import dev.margin.thread.ThreadDtos.MessageResponse;
import dev.margin.thread.ThreadDtos.PatchThreadRequest;
import dev.margin.thread.ThreadDtos.QueuedAiReviewResponse;
import dev.margin.thread.ThreadDtos.ThreadResponse;
import dev.margin.thread.ThreadDtos.ThreadSummary;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ThreadController {

    private final ThreadService threadService;
    private final ThreadAiReviewService threadAiReviewService;
    private final CurrentUser currentUser;

    public ThreadController(ThreadService threadService, ThreadAiReviewService threadAiReviewService,
                            CurrentUser currentUser) {
        this.threadService = threadService;
        this.threadAiReviewService = threadAiReviewService;
        this.currentUser = currentUser;
    }

    @PostMapping("/api/v1/repos/{repoId}/threads")
    public ResponseEntity<ThreadResponse> create(@PathVariable UUID repoId,
                                                 @Valid @RequestBody CreateThreadRequest request,
                                                 @org.springframework.web.bind.annotation.RequestHeader(
                                                         value = "Idempotency-Key", required = false) String key,
                                                 jakarta.servlet.http.HttpServletRequest servletRequest) {
        return writeResponse(threadService.create(currentUser.id(), repoId, request, key,
                servletRequest.getRequestURI()));
    }

    @GetMapping("/api/v1/repos/{repoId}/threads")
    public List<ThreadSummary> list(@PathVariable UUID repoId) {
        return threadService.list(currentUser.id(), repoId);
    }

    @PostMapping("/api/v1/repos/{repoId}/threads/ai-review-all")
    public ResponseEntity<QueuedAiReviewResponse> queueAllReviews(
            @PathVariable UUID repoId,
            @RequestBody(required = false) BatchAiReviewRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(
                    value = "Idempotency-Key", required = false) String key,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        return writeResponse(threadAiReviewService.queueBatch(currentUser.id(), repoId, request, key,
                servletRequest.getRequestURI()));
    }

    @PostMapping("/api/v1/threads/{threadId}/ai/review-triage")
    public ResponseEntity<QueuedAiReviewResponse> queueThreadReview(
            @PathVariable UUID threadId,
            @org.springframework.web.bind.annotation.RequestHeader(
                    value = "Idempotency-Key", required = false) String key,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        return writeResponse(threadAiReviewService.queueThread(currentUser.id(), threadId, key,
                servletRequest.getRequestURI()));
    }

    @GetMapping("/api/v1/threads/{threadId}")
    public ThreadResponse get(@PathVariable UUID threadId) {
        return threadService.get(currentUser.id(), threadId);
    }

    @PatchMapping("/api/v1/threads/{threadId}")
    public ThreadResponse patch(@PathVariable UUID threadId, @Valid @RequestBody PatchThreadRequest request) {
        return threadService.patch(currentUser.id(), threadId, request);
    }

    @GetMapping("/api/v1/threads/{threadId}/messages")
    public MessagePage messages(@PathVariable UUID threadId,
                                @RequestParam(required = false) String cursor,
                                @RequestParam(defaultValue = "30") int limit) {
        return threadService.messages(currentUser.id(), threadId, cursor, limit);
    }

    @PostMapping("/api/v1/threads/{threadId}/messages")
    public ResponseEntity<MessageResponse> postMessage(
            @PathVariable UUID threadId,
            @Valid @RequestBody CreateMessageRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(
                    value = "Idempotency-Key", required = false) String key,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        return writeResponse(threadService.postMessage(currentUser.id(), threadId, request, key,
                servletRequest.getRequestURI()));
    }

    private static <T> ResponseEntity<T> writeResponse(IdempotencyService.Result<T> result) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.statusCode());
        if (result.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(result.body());
    }
}
