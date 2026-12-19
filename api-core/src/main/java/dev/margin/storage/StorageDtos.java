package dev.margin.storage;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public final class StorageDtos {

    private StorageDtos() {
    }

    public record PresignAttachmentRequest(
            @NotBlank @Size(max = 255) String originalFilename,
            @NotBlank @Size(max = 100) String contentType,
            @NotNull @Positive Long byteSize) {
    }

    public record PresignDocumentRequest(
            @NotBlank @Size(max = 255) String originalFilename,
            @NotBlank @Size(max = 100) String contentType,
            @NotNull @Positive Long byteSize,
            @NotBlank @jakarta.validation.constraints.Pattern(regexp = "^[a-f0-9]{64}$") String sha256Hex,
            @NotNull DocumentVisibility visibility) {
    }

    public record AttachmentPresignResponse(UUID attachmentId, String uploadUrl,
                                            long expiresInSeconds, Map<String, String> requiredHeaders) {
    }

    public record DocumentPresignResponse(UUID documentId, String uploadUrl,
                                          long expiresInSeconds, Map<String, String> requiredHeaders) {
    }

    public record DownloadUrlResponse(String downloadUrl, long expiresInSeconds) {
    }

    public record AttachmentResponse(UUID id, UUID threadId, String originalFilename,
                                     String contentType, long byteSize, String status,
                                     Instant createdAt) {
    }

    public record DocumentResponse(UUID id, UUID repoId, String originalFilename, String contentType,
                                   long byteSize, String sha256Hex, DocumentVisibility visibility,
                                   String ingestionStatus, Integer pageCount, Instant createdAt,
                                   Instant updatedAt) {
    }
}
