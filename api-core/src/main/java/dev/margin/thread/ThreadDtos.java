package dev.margin.thread;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class ThreadDtos {

    private ThreadDtos() {
    }

    public record CreateThreadRequest(
            @NotBlank @Size(max = 200) String title,
            @Size(max = 20_000) String initialMessage,
            @Size(max = 20) List<@NotNull UUID> attachmentIds) {
    }

    public record PatchThreadRequest(@NotNull ThreadStatus status) {
    }

    public record CreateMessageRequest(
            @NotBlank @Size(max = 20_000) String body,
            @Size(max = 20) List<@NotNull UUID> attachmentIds) {
    }

    public record ThreadResponse(UUID id, UUID repoId, UUID studentId, String studentDisplayName,
                                 String studentEmail, String title, ThreadStatus status,
                                 Instant lastMessageAt, Instant createdAt, Instant updatedAt,
                                 ThreadAiReview aiReview) {
    }

    public record ThreadSummary(UUID id, UUID repoId, UUID studentId, String studentDisplayName,
                                String studentEmail, String title, ThreadStatus status,
                                Instant lastMessageAt, long messageCount, ThreadAiReview aiReview) {
    }

    public record ThreadAiReview(String status, String verdict, String shortNote,
                                 List<ThreadAiReviewSource> sources, Instant updatedAt,
                                 String errorMessage, boolean isStale) {
    }

    public record ThreadAiReviewSource(String filename, Integer pageNumber, String visibility) {
    }

    public record BatchAiReviewRequest(List<UUID> threadIds, Boolean onlyOpen) {
    }

    public record QueuedAiReviewResponse(int queuedCount, List<UUID> threadIds) {
    }

    public record AttachmentSummary(UUID id, String originalFilename, String contentType,
                                    long byteSize, String status) {
    }

    public record MessageResponse(UUID id, UUID threadId, UUID senderId, String senderDisplayName,
                                  String senderType, String body, Instant createdAt,
                                  List<AttachmentSummary> attachments) {
    }

    public record MessagePage(List<MessageResponse> items, String nextCursor, boolean hasMore) {
    }
}
