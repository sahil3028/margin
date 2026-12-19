package dev.margin.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import javax.imageio.ImageIO;

import dev.margin.AbstractApiIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

@SpringBootTest
@AutoConfigureMockMvc
class StorageAndDocumentPipelineIntegrationTest extends AbstractApiIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private S3Client s3Client;
    @Autowired private StringRedisTemplate redisTemplate;
    @Test
    void sanitizesAttachmentsRejectsSpoofsAndQueuesVisibleDocuments() throws Exception {
        String unique = UUID.randomUUID().toString();
        Account mentor = register("storage-mentor-" + unique + "@example.test", "Mentor");
        Account studentA = register("storage-student-a-" + unique + "@example.test", "Student A");
        Account studentB = register("storage-student-b-" + unique + "@example.test", "Student B");
        String repoId = createRepository(mentor, "storage-repo-" + unique);
        addMember(mentor, repoId, studentA.email(), "SUBMITTER");
        addMember(mentor, repoId, studentB.email(), "SUBMITTER");
        String threadId = createThread(studentA, repoId);

        byte[] jpeg = jpegWithExifMarker();
        JsonNode jpegPresign = body(mockMvc.perform(post("/api/v1/threads/{threadId}/attachments/presign", threadId)
                        .header("Authorization", bearer(studentA)).contentType("application/json")
                        .content("{\"originalFilename\":\"photo.jpg\",\"contentType\":\"image/jpeg\",\"byteSize\":"
                                + jpeg.length + "}"))
                .andExpect(status().isCreated()).andReturn());
        putPresigned(jpegPresign, "image/jpeg", jpeg);
        String attachmentId = jpegPresign.path("attachmentId").asText();
        mockMvc.perform(post("/api/v1/attachments/{attachmentId}/finalize", attachmentId)
                        .header("Authorization", bearer(studentA)))
                .andExpect(status().isOk());

        JsonNode download = body(mockMvc.perform(get("/api/v1/attachments/{attachmentId}/download-url", attachmentId)
                        .header("Authorization", bearer(studentA)))
                .andExpect(status().isOk()).andReturn());
        byte[] cleanedJpeg = getPresigned(download.path("downloadUrl").asText());
        assertThat(cleanedJpeg).startsWith((byte) 0xff, (byte) 0xd8, (byte) 0xff);
        assertThat(new String(cleanedJpeg, StandardCharsets.ISO_8859_1)).doesNotContain("SECRET_GPS_TAG");
        assertThat(ImageIO.read(new java.io.ByteArrayInputStream(cleanedJpeg))).isNotNull();
        mockMvc.perform(get("/api/v1/attachments/{attachmentId}/download-url", attachmentId)
                        .header("Authorization", bearer(studentB)))
                .andExpect(status().isNotFound());

        byte[] spoofedPdf = "not a pdf".getBytes(StandardCharsets.UTF_8);
        JsonNode spoofPresign = body(mockMvc.perform(post("/api/v1/threads/{threadId}/attachments/presign", threadId)
                        .header("Authorization", bearer(studentA)).contentType("application/json")
                        .content("{\"originalFilename\":\"spoof.pdf\",\"contentType\":\"application/pdf\",\"byteSize\":"
                                + spoofedPdf.length + "}"))
                .andExpect(status().isCreated()).andReturn());
        putPresigned(spoofPresign, "application/pdf", spoofedPdf);
        String spoofAttachmentId = spoofPresign.path("attachmentId").asText();
        mockMvc.perform(post("/api/v1/attachments/{attachmentId}/finalize", spoofAttachmentId)
                        .header("Authorization", bearer(studentA)))
                .andExpect(status().isBadRequest());
        String spoofKey = "repos/" + repoId + "/threads/" + threadId + "/attachments/" + spoofAttachmentId;
        assertThat(objectExists(spoofKey)).isFalse();

        byte[] pdf = "%PDF-1.4\n% Margin integration fixture\n".getBytes(StandardCharsets.US_ASCII);
        String pdfSha = sha256(pdf);
        JsonNode solutionPresign = presignDocument(mentor, repoId, "solution.pdf", "application/pdf",
                pdf, pdfSha, "SOLUTION");
        putPresigned(solutionPresign, "application/pdf", pdf);
        String solutionId = solutionPresign.path("documentId").asText();
        JsonNode solutionResponse = body(mockMvc.perform(post(
                                "/api/v1/repos/{repoId}/documents/{documentId}/finalize", repoId, solutionId)
                        .header("Authorization", bearer(mentor)))
                .andExpect(status().isOk()).andReturn());
        assertThat(solutionResponse.path("ingestionStatus").asText()).isEqualTo("QUEUED");
        String queuedJob = redisTemplate.opsForList().leftPop("margin:ingestion:queue");
        assertThat(queuedJob).isNotNull();
        JsonNode job = objectMapper.readTree(queuedJob);
        assertThat(job.path("documentId").asText()).isEqualTo(solutionId);
        assertThat(job.path("repoId").asText()).isEqualTo(repoId);
        assertThat(job.path("ownerId").asText()).isEqualTo(mentor.id());
        assertThat(job.path("visibility").asText()).isEqualTo("SOLUTION");
        assertThat(job.path("sha256Hex").asText()).isEqualTo(pdfSha);
        assertThat(job.path("attempt").asInt()).isZero();

        mockMvc.perform(post("/api/v1/repos/{repoId}/documents/presign", repoId)
                        .header("Authorization", bearer(mentor)).contentType("application/json")
                        .content(documentRequest("duplicate.pdf", "application/pdf", pdf, pdfSha, "SOLUTION")))
                .andExpect(status().isConflict());

        byte[] safeText = "Student-safe reference notes\n".getBytes(StandardCharsets.UTF_8);
        JsonNode safePresign = presignDocument(mentor, repoId, "notes.txt", "text/plain",
                safeText, sha256(safeText), "STUDENT_SAFE");
        putPresigned(safePresign, "text/plain", safeText);
        String safeId = safePresign.path("documentId").asText();
        mockMvc.perform(post("/api/v1/repos/{repoId}/documents/{documentId}/finalize", repoId, safeId)
                        .header("Authorization", bearer(mentor)))
                .andExpect(status().isOk());

        JsonNode studentDocs = body(mockMvc.perform(get("/api/v1/repos/{repoId}/documents", repoId)
                        .header("Authorization", bearer(studentA)))
                .andExpect(status().isOk()).andReturn());
        assertThat(studentDocs.size()).isEqualTo(1);
        assertThat(studentDocs.get(0).path("id").asText()).isEqualTo(safeId);
        mockMvc.perform(get("/api/v1/repos/{repoId}/documents/{documentId}/download-url", repoId, solutionId)
                        .header("Authorization", bearer(studentA)))
                .andExpect(status().isNotFound());

        String docKey = "repos/" + repoId + "/documents/" + solutionId;
        assertThat(objectExists(docKey)).isTrue();
    }

    private JsonNode presignDocument(Account account, String repoId, String filename, String contentType,
                                     byte[] bytes, String sha256, String visibility) throws Exception {
        return body(mockMvc.perform(post("/api/v1/repos/{repoId}/documents/presign", repoId)
                        .header("Authorization", bearer(account)).contentType("application/json")
                        .content(documentRequest(filename, contentType, bytes, sha256, visibility)))
                .andExpect(status().isCreated()).andReturn());
    }

    private String documentRequest(String filename, String contentType, byte[] bytes,
                                   String sha256, String visibility) {
        return "{\"originalFilename\":\"" + filename + "\",\"contentType\":\"" + contentType
                + "\",\"byteSize\":" + bytes.length + ",\"sha256Hex\":\"" + sha256
                + "\",\"visibility\":\"" + visibility + "\"}";
    }

    private void putPresigned(JsonNode presign, String contentType, byte[] bytes) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(presign.path("uploadUrl").asText()))
                .header("Content-Type", contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<byte[]> response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isBetween(200, 299)
                .withFailMessage("Presigned S3 upload failed: %s %s", response.statusCode(),
                        new String(response.body(), StandardCharsets.UTF_8));
    }

    private byte[] getPresigned(String url) throws Exception {
        HttpResponse<byte[]> response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private boolean objectExists(String key) {
        try {
            s3Client.headObject(HeadObjectRequest.builder().bucket(S3_BUCKET).key(key).build());
            return true;
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404) return false;
            throw exception;
        }
    }

    private String createRepository(Account owner, String slug) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/repos")
                        .header("Authorization", bearer(owner)).contentType("application/json")
                        .content("{\"slug\":\"" + slug + "\",\"title\":\"Storage Test\","
                                + "\"taskPrompt\":\"Upload references\"}"))
                .andExpect(status().isCreated()).andReturn();
        return body(result).path("id").asText();
    }

    private void addMember(Account owner, String repoId, String email, String role) throws Exception {
        mockMvc.perform(post("/api/v1/repos/{repoId}/members", repoId)
                        .header("Authorization", bearer(owner)).contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isOk());
    }

    private String createThread(Account student, String repoId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/repos/{repoId}/threads", repoId)
                        .header("Authorization", bearer(student)).contentType("application/json")
                        .content("{\"title\":\"Submission\"}"))
                .andExpect(status().isCreated()).andReturn();
        return body(result).path("id").asText();
    }

    private Account register(String email, String displayName) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/register").contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"displayName\":\"" + displayName
                                + "\",\"password\":\"correct-horse-battery\"}"))
                .andExpect(status().isCreated()).andReturn();
        JsonNode json = body(result);
        return new Account(email, json.path("user").path("id").asText(), json.path("accessToken").asText());
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static String bearer(Account account) {
        return "Bearer " + account.accessToken();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] jpegWithExifMarker() throws Exception {
        BufferedImage image = new BufferedImage(12, 12, BufferedImage.TYPE_INT_RGB);
        image.setRGB(4, 5, 0x123456);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "jpeg", encoded)).isTrue();
        byte[] original = encoded.toByteArray();
        byte[] marker = "SECRET_GPS_TAG".getBytes(StandardCharsets.US_ASCII);
        int segmentLength = marker.length + 2;
        ByteArrayOutputStream withExif = new ByteArrayOutputStream();
        withExif.write(original, 0, 2);
        withExif.write(0xff);
        withExif.write(0xe1);
        withExif.write((segmentLength >>> 8) & 0xff);
        withExif.write(segmentLength & 0xff);
        withExif.write(marker);
        withExif.write(original, 2, original.length - 2);
        return withExif.toByteArray();
    }

    private record Account(String email, String id, String accessToken) {
    }
}
