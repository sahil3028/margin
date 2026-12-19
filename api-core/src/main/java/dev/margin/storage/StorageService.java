package dev.margin.storage;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.margin.api.ApiProblemException;
import dev.margin.db.RlsTransactionRunner;
import dev.margin.repo.RepoRole;
import dev.margin.storage.FileContentValidator.InvalidFileException;
import dev.margin.storage.StorageDtos.AttachmentPresignResponse;
import dev.margin.storage.StorageDtos.AttachmentResponse;
import dev.margin.storage.StorageDtos.DocumentPresignResponse;
import dev.margin.storage.StorageDtos.DocumentResponse;
import dev.margin.storage.StorageDtos.DownloadUrlResponse;
import dev.margin.storage.StorageDtos.PresignAttachmentRequest;
import dev.margin.storage.StorageDtos.PresignDocumentRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class StorageService {

    private static final Logger LOGGER = LoggerFactory.getLogger(StorageService.class);

    private final JdbcClient jdbcClient;
    private final RlsTransactionRunner rlsTransactionRunner;
    private final S3Presigner s3Presigner;
    private final S3ObjectStore objectStore;
    private final ImageMetadataStripper imageMetadataStripper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final String bucket;
    private final Duration presignTtl;
    private final long maxAttachmentBytes;
    private final long maxDocumentBytes;
    private final String ingestionQueue;

    public StorageService(JdbcClient jdbcClient, RlsTransactionRunner rlsTransactionRunner,
                          S3Presigner s3Presigner, S3ObjectStore objectStore,
                          ImageMetadataStripper imageMetadataStripper, StringRedisTemplate redisTemplate,
                          ObjectMapper objectMapper, Clock clock,
                          @Value("${margin.storage.bucket}") String bucket,
                          @Value("${margin.storage.presign-ttl-seconds:60}") long presignTtlSeconds,
                          @Value("${margin.storage.max-attachment-bytes:10485760}") long maxAttachmentBytes,
                          @Value("${margin.storage.max-document-bytes:26214400}") long maxDocumentBytes,
                          @Value("${margin.redis.ingestion-queue:margin:ingestion:queue}") String ingestionQueue) {
        this.jdbcClient = jdbcClient;
        this.rlsTransactionRunner = rlsTransactionRunner;
        this.s3Presigner = s3Presigner;
        this.objectStore = objectStore;
        this.imageMetadataStripper = imageMetadataStripper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.bucket = bucket;
        this.presignTtl = Duration.ofSeconds(presignTtlSeconds);
        this.maxAttachmentBytes = maxAttachmentBytes;
        this.maxDocumentBytes = maxDocumentBytes;
        this.ingestionQueue = ingestionQueue;
    }

    public AttachmentPresignResponse presignAttachment(UUID userId, UUID threadId,
                                                       PresignAttachmentRequest request) {
        String contentType = normalizedContentType(request.contentType(), FileContentValidator.ATTACHMENT_TYPES);
        long byteSize = validateSize(request.byteSize(), maxAttachmentBytes);
        String filename = validateFilename(request.originalFilename());
        UUID attachmentId = UUID.randomUUID();
        AttachmentTarget target = rlsTransactionRunner.runAsUser(userId, () -> {
            UUID repoId = jdbcClient.sql("SELECT repo_id FROM threads WHERE id = :threadId")
                    .param("threadId", threadId)
                    .query(UUID.class)
                    .optional()
                    .orElseThrow(() -> ApiProblemException.notFound("Thread not found."));
            String objectKey = "repos/" + repoId + "/threads/" + threadId + "/attachments/" + attachmentId;
            insertAttachmentPresign(attachmentId, repoId, threadId, userId,
                    objectKey, filename, contentType, byteSize);
            return new AttachmentTarget(attachmentId, repoId, threadId, objectKey);
        });
        PresignedPutObjectRequest signed = presignPut(target.objectKey(), contentType);
        return new AttachmentPresignResponse(target.id(), signed.url().toExternalForm(),
                presignTtl.toSeconds(), Map.of("Content-Type", contentType));
    }

    public AttachmentResponse finalizeAttachment(UUID userId, UUID attachmentId) {
        AttachmentRecord attachment = rlsTransactionRunner.runAsUser(userId, () -> {
            AttachmentRecord found = loadAttachment(attachmentId)
                    .orElseThrow(() -> ApiProblemException.notFound("Attachment not found."));
            if (!"UPLOADING".equals(found.status())) {
                throw ApiProblemException.conflict("The attachment is not awaiting upload finalization.");
            }
            return found;
        });

        VerifiedObject verified;
        try {
            byte[] original = objectStore.download(attachment.objectKey(), maxAttachmentBytes);
            if (original.length != attachment.byteSize()) {
                throw new InvalidFileException("The uploaded object size does not match the declared size.");
            }
            FileContentValidator.validate(attachment.contentType(), original);
            byte[] sanitized = imageMetadataStripper.stripForSupportedImage(attachment.contentType(), original);
            if (!Arrays.equals(original, sanitized)) {
                objectStore.replace(attachment.objectKey(), attachment.contentType(), sanitized);
            }
            verified = new VerifiedObject(sha256(sanitized), sanitized.length);
        } catch (InvalidFileException exception) {
            failAttachment(userId, attachment, exception.getMessage());
            throw ApiProblemException.badRequest(exception.getMessage());
        } catch (RuntimeException exception) {
            boolean missingObject = isNotFound(exception);
            failAttachment(userId, attachment, "Uploaded object verification failed.");
            if (missingObject) {
                throw ApiProblemException.badRequest("The uploaded object is missing.");
            }
            LOGGER.warn("S3 verification failed for attachment {}", attachmentId, exception);
            throw ApiProblemException.badGateway("The uploaded attachment could not be verified.");
        }

        return rlsTransactionRunner.runAsUser(userId, () -> {
            int updated = jdbcClient.sql("""
                            UPDATE attachments
                            SET status = 'READY', byte_size = :byteSize, sha256_hex = :sha256, content_type = :contentType
                            WHERE id = :id AND status = 'UPLOADING'
                            """)
                    .param("byteSize", verified.storedByteSize())
                    .param("sha256", verified.storedSha256())
                    .param("contentType", attachment.contentType())
                    .param("id", attachmentId)
                    .update();
            if (updated != 1) {
                throw ApiProblemException.conflict("The attachment was finalized by another request.");
            }
            return loadAttachment(attachmentId).map(StorageService::toAttachmentResponse)
                    .orElseThrow(() -> ApiProblemException.notFound("Attachment not found."));
        });
    }

    public DownloadUrlResponse attachmentDownloadUrl(UUID userId, UUID attachmentId) {
        AttachmentRecord attachment = rlsTransactionRunner.runAsUser(userId, () ->
                loadAttachment(attachmentId).orElseThrow(() -> ApiProblemException.notFound("Attachment not found.")));
        if (!"READY".equals(attachment.status())) {
            throw ApiProblemException.notFound("Attachment not found.");
        }
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(attachment.objectKey())
                .responseContentDisposition(contentDisposition(attachment.originalFilename()))
                .build();
        PresignedGetObjectRequest signed = s3Presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(presignTtl)
                .getObjectRequest(request)
                .build());
        return new DownloadUrlResponse(signed.url().toExternalForm(), presignTtl.toSeconds());
    }

    public DocumentPresignResponse presignDocument(UUID userId, UUID repoId,
                                                   PresignDocumentRequest request) {
        String contentType = normalizedContentType(request.contentType(), FileContentValidator.DOCUMENT_TYPES);
        long byteSize = validateSize(request.byteSize(), maxDocumentBytes);
        String filename = validateFilename(request.originalFilename());
        UUID documentId = UUID.randomUUID();
        String objectKey = "repos/" + repoId + "/documents/" + documentId;
        PresignedPutObjectRequest signed = presignPut(objectKey, contentType);
        try {
            rlsTransactionRunner.runAsUser(userId, () -> {
                requireReviewer(repoId, userId);
                boolean duplicate = jdbcClient.sql("""
                                SELECT EXISTS (
                                    SELECT 1 FROM repo_documents
                                    WHERE repo_id = :repoId AND sha256_hex = :sha256
                                )
                                """)
                        .param("repoId", repoId)
                        .param("sha256", request.sha256Hex())
                        .query(Boolean.class)
                        .single();
                if (duplicate) {
                    throw ApiProblemException.conflict("A document with this SHA-256 already exists in the repository.");
                }
                jdbcClient.sql("""
                                INSERT INTO repo_documents
                                    (id, repo_id, uploaded_by, object_key, original_filename, content_type,
                                     byte_size, sha256_hex, visibility, ingestion_status)
                                VALUES
                                    (:id, :repoId, :userId, :objectKey, :filename, :contentType,
                                     :byteSize, :sha256, :visibility, 'UPLOADING')
                                """)
                        .param("id", documentId)
                        .param("repoId", repoId)
                        .param("userId", userId)
                        .param("objectKey", objectKey)
                        .param("filename", filename)
                        .param("contentType", contentType)
                        .param("byteSize", byteSize)
                        .param("sha256", request.sha256Hex())
                        .param("visibility", request.visibility().name())
                        .update();
                return null;
            });
        } catch (DataIntegrityViolationException exception) {
            throw ApiProblemException.conflict("A document with this SHA-256 already exists in the repository.");
        }
        return new DocumentPresignResponse(documentId, signed.url().toExternalForm(),
                presignTtl.toSeconds(), Map.of("Content-Type", contentType));
    }

    public DocumentResponse finalizeDocument(UUID userId, UUID repoId, UUID documentId) {
        DocumentRecord document = rlsTransactionRunner.runAsUser(userId, () -> {
            requireReviewer(repoId, userId);
            DocumentRecord found = loadDocument(repoId, documentId)
                    .orElseThrow(() -> ApiProblemException.notFound("Document not found."));
            if (!"UPLOADING".equals(found.ingestionStatus())) {
                throw ApiProblemException.conflict("The document is not awaiting upload finalization.");
            }
            return found;
        });

        long storedByteSize;
        try {
            byte[] original = objectStore.download(document.objectKey(), maxDocumentBytes);
            if (original.length != document.byteSize()) {
                throw new InvalidFileException("The uploaded object size does not match the declared size.");
            }
            if (!sha256(original).equals(document.sha256Hex())) {
                throw new InvalidFileException("The uploaded object SHA-256 does not match the declared value.");
            }
            FileContentValidator.validate(document.contentType(), original);
            byte[] sanitized = imageMetadataStripper.stripForSupportedImage(document.contentType(), original);
            if (!Arrays.equals(original, sanitized)) {
                objectStore.replace(document.objectKey(), document.contentType(), sanitized);
            }
            storedByteSize = sanitized.length;
        } catch (InvalidFileException exception) {
            failDocument(userId, repoId, documentId, document.objectKey(), exception.getMessage(), true);
            throw ApiProblemException.badRequest(exception.getMessage());
        } catch (RuntimeException exception) {
            boolean missingObject = isNotFound(exception);
            failDocument(userId, repoId, documentId, document.objectKey(),
                    "Uploaded object verification failed.", true);
            if (missingObject) {
                throw ApiProblemException.badRequest("The uploaded object is missing.");
            }
            LOGGER.warn("S3 verification failed for document {}", documentId, exception);
            throw ApiProblemException.badGateway("The uploaded document could not be verified.");
        }

        DocumentResponse queued = rlsTransactionRunner.runAsUser(userId, () -> {
            int updated = jdbcClient.sql("""
                            UPDATE repo_documents
                            SET ingestion_status = 'QUEUED', byte_size = :byteSize,
                                error_message = NULL, updated_at = now()
                            WHERE id = :documentId AND repo_id = :repoId AND ingestion_status = 'UPLOADING'
                            """)
                    .param("documentId", documentId)
                    .param("repoId", repoId)
                    .param("byteSize", storedByteSize)
                    .update();
            if (updated != 1) {
                throw ApiProblemException.conflict("The document was finalized by another request.");
            }
            return loadDocumentResponse(repoId, documentId)
                    .orElseThrow(() -> ApiProblemException.notFound("Document not found."));
        });

        try {
            String payload = objectMapper.writeValueAsString(new IngestionJob(
                    UUID.randomUUID(), document.id(), document.repoId(), document.ownerId(), document.objectKey(),
                    document.originalFilename(), document.contentType(), document.visibility(),
                    document.sha256Hex(), 0, clock.instant()));
            redisTemplate.opsForList().rightPush(ingestionQueue, payload);
        } catch (RuntimeException exception) {
            LOGGER.error("Unable to enqueue document {} for ingestion", documentId, exception);
            failDocument(userId, repoId, documentId, null, "Ingestion queue is unavailable.", false);
            throw ApiProblemException.serviceUnavailable("The document was verified but could not be queued for ingestion.");
        }
        return queued;
    }

    public List<DocumentResponse> listDocuments(UUID userId, UUID repoId) {
        return rlsTransactionRunner.runAsUser(userId, () -> {
            requireMember(repoId, userId);
            return jdbcClient.sql("""
                            SELECT id, repo_id, original_filename, content_type, byte_size, sha256_hex,
                                   visibility, ingestion_status, page_count, created_at, updated_at
                            FROM repo_documents
                            WHERE repo_id = :repoId
                            ORDER BY created_at DESC, id DESC
                            """)
                    .param("repoId", repoId)
                    .query((rs, rowNum) -> mapDocumentResponse(rs))
                    .list();
        });
    }

    public DownloadUrlResponse documentDownloadUrl(UUID userId, UUID repoId, UUID documentId) {
        DocumentRecord document = rlsTransactionRunner.runAsUser(userId, () -> loadDocument(repoId, documentId)
                .orElseThrow(() -> ApiProblemException.notFound("Document not found.")));
        if ("UPLOADING".equals(document.ingestionStatus()) || "FAILED".equals(document.ingestionStatus())) {
            throw ApiProblemException.notFound("Document not found.");
        }
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(document.objectKey())
                .responseContentDisposition(contentDisposition(document.originalFilename()))
                .build();
        PresignedGetObjectRequest signed = s3Presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(presignTtl)
                .getObjectRequest(request)
                .build());
        return new DownloadUrlResponse(signed.url().toExternalForm(), presignTtl.toSeconds());
    }

    public void deleteDocument(UUID userId, UUID repoId, UUID documentId) {
        DocumentRecord document = rlsTransactionRunner.runAsUser(userId, () -> {
            requireReviewer(repoId, userId);
            return loadDocument(repoId, documentId)
                    .orElseThrow(() -> ApiProblemException.notFound("Document not found."));
        });
        try {
            objectStore.delete(document.objectKey());
        } catch (RuntimeException exception) {
            LOGGER.warn("Unable to delete S3 object for document {}", documentId, exception);
            throw ApiProblemException.badGateway("The document object could not be deleted.");
        }
        rlsTransactionRunner.runAsUser(userId, () -> {
            int deleted = jdbcClient.sql("DELETE FROM repo_documents WHERE id = :documentId AND repo_id = :repoId")
                    .param("documentId", documentId)
                    .param("repoId", repoId)
                    .update();
            if (deleted != 1) {
                throw ApiProblemException.notFound("Document not found.");
            }
            return null;
        });
    }

    private PresignedPutObjectRequest presignPut(String objectKey, String contentType) {
        PutObjectRequest put = PutObjectRequest.builder().bucket(bucket).key(objectKey).contentType(contentType).build();
        return s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(presignTtl)
                .putObjectRequest(put)
                .build());
    }

    private void insertAttachmentPresign(UUID id, UUID repoId, UUID threadId, UUID userId,
                                         String objectKey, String filename, String contentType, long byteSize) {
        jdbcClient.sql("""
                        INSERT INTO attachments
                            (id, repo_id, thread_id, uploaded_by, object_key, original_filename,
                             content_type, byte_size, status)
                        VALUES
                            (:id, :repoId, :threadId, :userId, :objectKey, :filename,
                             :contentType, :byteSize, 'UPLOADING')
                        """)
                .param("id", id)
                .param("repoId", repoId)
                .param("threadId", threadId)
                .param("userId", userId)
                .param("objectKey", objectKey)
                .param("filename", filename)
                .param("contentType", contentType)
                .param("byteSize", byteSize)
                .update();
    }

    private Optional<AttachmentRecord> loadAttachment(UUID attachmentId) {
        return jdbcClient.sql("""
                        SELECT id, repo_id, thread_id, uploaded_by, object_key, original_filename,
                               content_type, byte_size, sha256_hex, status, created_at
                        FROM attachments WHERE id = :attachmentId
                        """)
                .param("attachmentId", attachmentId)
                .query((rs, rowNum) -> new AttachmentRecord(
                        rs.getObject("id", UUID.class), rs.getObject("repo_id", UUID.class),
                        rs.getObject("thread_id", UUID.class), rs.getObject("uploaded_by", UUID.class),
                        rs.getString("object_key"), rs.getString("original_filename"),
                        rs.getString("content_type"), rs.getLong("byte_size"), rs.getString("sha256_hex"),
                        rs.getString("status"), instant(rs, "created_at")))
                .optional();
    }

    private Optional<DocumentRecord> loadDocument(UUID repoId, UUID documentId) {
        return jdbcClient.sql("""
                        SELECT document.id, document.repo_id, document.uploaded_by, repository.owner_id,
                               document.object_key, document.original_filename, document.content_type,
                               document.byte_size, document.sha256_hex, document.visibility,
                               document.ingestion_status
                        FROM repo_documents AS document
                        JOIN repositories AS repository ON repository.id = document.repo_id
                        WHERE document.id = :documentId AND document.repo_id = :repoId
                        """)
                .param("documentId", documentId)
                .param("repoId", repoId)
                .query((rs, rowNum) -> new DocumentRecord(
                        rs.getObject("id", UUID.class), rs.getObject("repo_id", UUID.class),
                        rs.getObject("uploaded_by", UUID.class), rs.getString("object_key"),
                        rs.getObject("owner_id", UUID.class),
                        rs.getString("original_filename"), rs.getString("content_type"),
                        rs.getLong("byte_size"), rs.getString("sha256_hex"),
                        DocumentVisibility.valueOf(rs.getString("visibility")), rs.getString("ingestion_status")))
                .optional();
    }

    private void requireReviewer(UUID repoId, UUID userId) {
        RepoRole role = membershipRole(repoId, userId)
                .orElseThrow(() -> ApiProblemException.notFound("Repository not found."));
        if (role != RepoRole.OWNER && role != RepoRole.REVIEWER) {
            throw ApiProblemException.forbidden("OWNER or REVIEWER membership is required.");
        }
    }

    private void requireMember(UUID repoId, UUID userId) {
        if (membershipRole(repoId, userId).isEmpty()) {
            throw ApiProblemException.notFound("Repository not found.");
        }
    }

    private Optional<RepoRole> membershipRole(UUID repoId, UUID userId) {
        return jdbcClient.sql("SELECT role FROM repo_memberships WHERE repo_id = :repoId AND user_id = :userId")
                .param("repoId", repoId)
                .param("userId", userId)
                .query(String.class)
                .optional()
                .map(RepoRole::valueOf);
    }

    private void failAttachment(UUID userId, AttachmentRecord attachment, String safeError) {
        LOGGER.warn("Attachment {} failed upload validation: {}", attachment.id(), safeError);
        boolean removed = deleteUntrustedObject(attachment.objectKey());
        rlsTransactionRunner.runAsUser(userId, () -> {
            jdbcClient.sql("UPDATE attachments SET status = 'FAILED' WHERE id = :id AND status = 'UPLOADING'")
                    .param("id", attachment.id())
                    .update();
            return null;
        });
        if (!removed) {
            throw ApiProblemException.badGateway("The untrusted uploaded object could not be removed.");
        }
    }

    private void failDocument(UUID userId, UUID repoId, UUID documentId,
                              String objectKey, String safeError, boolean deleteObject) {
        boolean removed = !deleteObject || deleteUntrustedObject(objectKey);
        rlsTransactionRunner.runAsUser(userId, () -> {
            jdbcClient.sql("""
                            UPDATE repo_documents
                            SET ingestion_status = 'FAILED', error_message = :error, updated_at = now()
                            WHERE id = :id AND repo_id = :repoId
                            """)
                    .param("error", truncateError(safeError))
                    .param("id", documentId)
                    .param("repoId", repoId)
                    .update();
            return null;
        });
        if (!removed) {
            throw ApiProblemException.badGateway("The untrusted uploaded object could not be removed.");
        }
    }

    private boolean deleteUntrustedObject(String objectKey) {
        try {
            objectStore.delete(objectKey);
            return true;
        } catch (RuntimeException exception) {
            LOGGER.error("Unable to remove an untrusted uploaded object", exception);
            return false;
        }
    }

    private static AttachmentResponse toAttachmentResponse(AttachmentRecord attachment) {
        return new AttachmentResponse(attachment.id(), attachment.threadId(), attachment.originalFilename(),
                attachment.contentType(), attachment.byteSize(), attachment.status(), attachment.createdAt());
    }

    private static DocumentResponse mapDocumentResponse(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new DocumentResponse(rs.getObject("id", UUID.class), rs.getObject("repo_id", UUID.class),
                rs.getString("original_filename"), rs.getString("content_type"), rs.getLong("byte_size"),
                rs.getString("sha256_hex"), DocumentVisibility.valueOf(rs.getString("visibility")),
                rs.getString("ingestion_status"), (Integer) rs.getObject("page_count"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private Optional<DocumentResponse> loadDocumentResponse(UUID repoId, UUID documentId) {
        return jdbcClient.sql("""
                        SELECT id, repo_id, original_filename, content_type, byte_size, sha256_hex,
                               visibility, ingestion_status, page_count, created_at, updated_at
                        FROM repo_documents
                        WHERE id = :documentId AND repo_id = :repoId
                        """)
                .param("documentId", documentId)
                .param("repoId", repoId)
                .query((rs, rowNum) -> mapDocumentResponse(rs))
                .optional();
    }

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        return rs.getTimestamp(column).toInstant();
    }

    private static String normalizedContentType(String contentType, java.util.Set<String> allowedTypes) {
        String normalized = contentType.trim().toLowerCase(Locale.ROOT);
        if (!allowedTypes.contains(normalized)) {
            throw ApiProblemException.badRequest("The requested content type is not allowed.");
        }
        return normalized;
    }

    private static long validateSize(Long size, long maximum) {
        if (size == null || size <= 0 || size > maximum) {
            throw ApiProblemException.badRequest("The declared file size is outside the allowed range.");
        }
        return size;
    }

    private static String validateFilename(String filename) {
        String clean = filename == null ? "" : filename.strip();
        if (clean.isBlank() || clean.length() > 255 || clean.chars().anyMatch(Character::isISOControl)) {
            throw ApiProblemException.badRequest("The original filename is invalid.");
        }
        return clean;
    }

    private static String contentDisposition(String filename) {
        StringBuilder safe = new StringBuilder();
        for (char character : filename.toCharArray()) {
            if ((character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9') || character == '.'
                    || character == '_' || character == '-' || character == ' ') {
                safe.append(character);
            } else {
                safe.append('_');
            }
        }
        String value = safe.toString().strip().replaceAll("^[. ]+", "");
        if (value.isBlank() || value.equals("..")) {
            value = "download";
        }
        if (value.length() > 120) {
            value = value.substring(0, 120);
        }
        return "attachment; filename=\"" + value + "\"";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String truncateError(String error) {
        String safe = error == null || error.isBlank() ? "Uploaded object verification failed." : error;
        return safe.length() > 1000 ? safe.substring(0, 1000) : safe;
    }

    private static boolean isNotFound(RuntimeException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof software.amazon.awssdk.services.s3.model.S3Exception s3Exception) {
                return s3Exception.statusCode() == 404;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private record AttachmentTarget(UUID id, UUID repoId, UUID threadId, String objectKey) {
    }

    private record AttachmentRecord(UUID id, UUID repoId, UUID threadId, UUID uploadedBy, String objectKey,
                                    String originalFilename, String contentType, long byteSize, String sha256,
                                    String status, Instant createdAt) {
    }

    private record DocumentRecord(UUID id, UUID repoId, UUID uploadedBy, String objectKey,
                                  UUID ownerId,
                                  String originalFilename, String contentType, long byteSize,
                                  String sha256Hex, DocumentVisibility visibility, String ingestionStatus) {
    }

    private record VerifiedObject(String storedSha256, long storedByteSize) {
    }

    private record IngestionJob(UUID jobId, UUID documentId, UUID repoId, UUID ownerId, String objectKey,
                                String originalFilename, String contentType, DocumentVisibility visibility,
                                String sha256Hex, int attempt, Instant enqueuedAt) {
    }
}
