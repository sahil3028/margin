package dev.margin.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

@Component
public class S3ObjectStore {

    private final S3Client s3Client;
    private final String bucket;

    public S3ObjectStore(S3Client s3Client, @Value("${margin.storage.bucket}") String bucket) {
        this.s3Client = s3Client;
        this.bucket = bucket;
    }

    public byte[] download(String objectKey, long maxBytes) {
        GetObjectRequest request = GetObjectRequest.builder().bucket(bucket).key(objectKey).build();
        try (ResponseInputStream<GetObjectResponse> input = s3Client.getObject(request)) {
            Long contentLength = input.response().contentLength();
            if (contentLength != null && contentLength > maxBytes) {
                throw new FileContentValidator.InvalidFileException("The uploaded object exceeds the allowed size.");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream(
                    contentLength == null ? 8192 : (int) Math.min(contentLength, 1024 * 1024));
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new FileContentValidator.InvalidFileException("The uploaded object exceeds the allowed size.");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } catch (IOException exception) {
            throw new StorageAccessException("Unable to read the uploaded object.", exception);
        }
    }

    public void replace(String objectKey, String contentType, byte[] content) {
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .contentType(contentType)
                .contentLength((long) content.length)
                .build();
        s3Client.putObject(request, RequestBody.fromBytes(content));
    }

    public void delete(String objectKey) {
        s3Client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(objectKey).build());
    }

    public static final class StorageAccessException extends RuntimeException {
        public StorageAccessException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
