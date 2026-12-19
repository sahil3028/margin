package dev.margin.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Validates object bytes against the claimed MIME type without trusting filenames or headers. */
public final class FileContentValidator {

    public static final String JPEG = "image/jpeg";
    public static final String PNG = "image/png";
    public static final String WEBP = "image/webp";
    public static final String PDF = "application/pdf";
    public static final String DOCX =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    public static final String TEXT = "text/plain";
    public static final String MARKDOWN = "text/markdown";

    public static final Set<String> ATTACHMENT_TYPES = Set.of(JPEG, PNG, WEBP, PDF);
    public static final Set<String> DOCUMENT_TYPES = Set.of(PDF, DOCX, TEXT, MARKDOWN, JPEG, PNG);

    private static final int MAX_ZIP_ENTRIES = 10_000;
    private static final long MAX_UNCOMPRESSED_ZIP_BYTES = 100L * 1024L * 1024L;

    private FileContentValidator() {
    }

    public static void validate(String contentType, byte[] bytes) {
        switch (contentType.toLowerCase(Locale.ROOT)) {
            case JPEG -> require(bytes.length >= 3 && unsigned(bytes[0]) == 0xff
                            && unsigned(bytes[1]) == 0xd8 && unsigned(bytes[2]) == 0xff,
                    "The uploaded object is not a JPEG image.");
            case PNG -> require(bytes.length >= 8
                            && unsigned(bytes[0]) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4e
                            && bytes[3] == 0x47 && bytes[4] == 0x0d && bytes[5] == 0x0a
                            && bytes[6] == 0x1a && bytes[7] == 0x0a,
                    "The uploaded object is not a PNG image.");
            case WEBP -> require(bytes.length >= 12 && ascii(bytes, 0, "RIFF")
                            && ascii(bytes, 8, "WEBP"),
                    "The uploaded object is not a WebP image.");
            case PDF -> require(bytes.length >= 5 && ascii(bytes, 0, "%PDF-"),
                    "The uploaded object is not a PDF document.");
            case DOCX -> validateDocx(bytes);
            case TEXT, MARKDOWN -> validateUtf8Text(bytes);
            default -> throw new InvalidFileException("This file type is not allowed.");
        }
    }

    private static void validateDocx(byte[] bytes) {
        require(bytes.length >= 4 && unsigned(bytes[0]) == 0x50 && unsigned(bytes[1]) == 0x4b
                        && unsigned(bytes[2]) == 0x03 && unsigned(bytes[3]) == 0x04,
                "The uploaded object is not a DOCX document.");
        boolean contentTypes = false;
        boolean documentXml = false;
        int entryCount = 0;
        long expandedBytes = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw new InvalidFileException("The DOCX archive contains too many entries.");
                }
                String name = entry.getName();
                if (name.equals("[Content_Types].xml")) {
                    contentTypes = true;
                }
                if (name.equals("word/document.xml")) {
                    documentXml = true;
                }
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    expandedBytes += read;
                    if (expandedBytes > MAX_UNCOMPRESSED_ZIP_BYTES) {
                        throw new InvalidFileException("The DOCX archive expands beyond the allowed limit.");
                    }
                }
                zip.closeEntry();
            }
        } catch (IOException exception) {
            throw new InvalidFileException("The DOCX archive is corrupt.");
        }
        require(contentTypes && documentXml, "The ZIP archive is not a valid DOCX document.");
    }

    private static void validateUtf8Text(byte[] bytes) {
        for (byte value : bytes) {
            require(value != 0, "Text uploads must not contain NUL bytes.");
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (java.nio.charset.CharacterCodingException exception) {
            throw new InvalidFileException("Text uploads must contain valid UTF-8.");
        }
    }

    private static boolean ascii(byte[] bytes, int offset, String expected) {
        if (offset + expected.length() > bytes.length) {
            return false;
        }
        for (int index = 0; index < expected.length(); index++) {
            if (bytes[offset + index] != (byte) expected.charAt(index)) {
                return false;
            }
        }
        return true;
    }

    private static int unsigned(byte value) {
        return Byte.toUnsignedInt(value);
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new InvalidFileException(message);
        }
    }

    public static final class InvalidFileException extends RuntimeException {
        public InvalidFileException(String message) {
            super(message);
        }
    }
}
