package dev.margin.storage;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import org.springframework.stereotype.Component;

/** Decodes JPEG/PNG pixels and re-encodes without carrying source metadata forward. */
@Component
public final class ImageMetadataStripper {

    private static final long MAX_IMAGE_PIXELS = 25_000_000L;

    public byte[] stripForSupportedImage(String contentType, byte[] original) {
        if (!FileContentValidator.JPEG.equals(contentType) && !FileContentValidator.PNG.equals(contentType)) {
            return original;
        }

        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(original))) {
            if (input == null) {
                throw new FileContentValidator.InvalidFileException("The uploaded image could not be decoded.");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new FileContentValidator.InvalidFileException("The uploaded image could not be decoded.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_IMAGE_PIXELS) {
                    throw new FileContentValidator.InvalidFileException("The uploaded image dimensions exceed the allowed limit.");
                }
                BufferedImage decoded = reader.read(0);
                if (decoded == null) {
                    throw new FileContentValidator.InvalidFileException("The uploaded image could not be decoded.");
                }
                return encodeCleanPixels(decoded, contentType.equals(FileContentValidator.JPEG) ? "jpeg" : "png");
            } finally {
                reader.dispose();
            }
        } catch (IOException exception) {
            throw new FileContentValidator.InvalidFileException("The uploaded image could not be decoded or sanitized.");
        }
    }

    private static byte[] encodeCleanPixels(BufferedImage source, String format) throws IOException {
        int type = format.equals("jpeg") || !source.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB;
        BufferedImage clean = new BufferedImage(source.getWidth(), source.getHeight(), type);
        Graphics2D graphics = clean.createGraphics();
        try {
            if (format.equals("jpeg")) {
                graphics.setColor(java.awt.Color.WHITE);
                graphics.fillRect(0, 0, clean.getWidth(), clean.getHeight());
            }
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }

        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName(format);
        if (!writers.hasNext()) {
            throw new IOException("No image writer for format " + format);
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.write(null, new IIOImage(clean, null, null), writer.getDefaultWriteParam());
            output.flush();
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
