package dev.margin.storage;

import java.util.List;
import java.util.UUID;

import dev.margin.security.CurrentUser;
import dev.margin.storage.StorageDtos.AttachmentPresignResponse;
import dev.margin.storage.StorageDtos.AttachmentResponse;
import dev.margin.storage.StorageDtos.DocumentPresignResponse;
import dev.margin.storage.StorageDtos.DocumentResponse;
import dev.margin.storage.StorageDtos.DownloadUrlResponse;
import dev.margin.storage.StorageDtos.PresignAttachmentRequest;
import dev.margin.storage.StorageDtos.PresignDocumentRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StorageController {

    private final StorageService storageService;
    private final CurrentUser currentUser;

    public StorageController(StorageService storageService, CurrentUser currentUser) {
        this.storageService = storageService;
        this.currentUser = currentUser;
    }

    @PostMapping("/api/v1/threads/{threadId}/attachments/presign")
    public ResponseEntity<AttachmentPresignResponse> presignAttachment(
            @PathVariable UUID threadId, @Valid @RequestBody PresignAttachmentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(storageService.presignAttachment(currentUser.id(), threadId, request));
    }

    @PostMapping("/api/v1/attachments/{attachmentId}/finalize")
    public AttachmentResponse finalizeAttachment(@PathVariable UUID attachmentId) {
        return storageService.finalizeAttachment(currentUser.id(), attachmentId);
    }

    @GetMapping("/api/v1/attachments/{attachmentId}/download-url")
    public DownloadUrlResponse attachmentDownloadUrl(@PathVariable UUID attachmentId) {
        return storageService.attachmentDownloadUrl(currentUser.id(), attachmentId);
    }

    @PostMapping("/api/v1/repos/{repoId}/documents/presign")
    public ResponseEntity<DocumentPresignResponse> presignDocument(
            @PathVariable UUID repoId, @Valid @RequestBody PresignDocumentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(storageService.presignDocument(currentUser.id(), repoId, request));
    }

    @PostMapping("/api/v1/repos/{repoId}/documents/{documentId}/finalize")
    public DocumentResponse finalizeDocument(@PathVariable UUID repoId, @PathVariable UUID documentId) {
        return storageService.finalizeDocument(currentUser.id(), repoId, documentId);
    }

    @GetMapping("/api/v1/repos/{repoId}/documents")
    public List<DocumentResponse> documents(@PathVariable UUID repoId) {
        return storageService.listDocuments(currentUser.id(), repoId);
    }

    @GetMapping("/api/v1/repos/{repoId}/documents/{documentId}/download-url")
    public DownloadUrlResponse documentDownloadUrl(@PathVariable UUID repoId, @PathVariable UUID documentId) {
        return storageService.documentDownloadUrl(currentUser.id(), repoId, documentId);
    }

    @DeleteMapping("/api/v1/repos/{repoId}/documents/{documentId}")
    public ResponseEntity<Void> deleteDocument(@PathVariable UUID repoId, @PathVariable UUID documentId) {
        storageService.deleteDocument(currentUser.id(), repoId, documentId);
        return ResponseEntity.noContent().build();
    }
}
