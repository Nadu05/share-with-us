package com.sharewithus.gateway;

import com.sharewithus.common.DownloadFileDescriptor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Writes compliant HTTP/1.1 responses directly onto a raw socket OutputStream.
 */
public final class HttpResponseWriter {

    private static final int STREAM_BUFFER_SIZE = 65_536;

    private HttpResponseWriter() {
    }

    public static void writeText(
            OutputStream out,
            int statusCode,
            String reasonPhrase,
            String body,
            Map<String, String> extraHeaders,
            boolean headOnly) throws IOException {
        byte[] bodyBytes = (body != null ? body : "").getBytes(StandardCharsets.UTF_8);
        StringBuilder headers = new StringBuilder();
        headers.append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase).append("\r\n");
        headers.append("Server: ShareWithUs-HTTP/1.1\r\n");
        headers.append("Content-Type: text/plain; charset=utf-8\r\n");
        headers.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        headers.append("Cache-Control: no-store\r\n");
        headers.append("Connection: close\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                headers.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
        }
        headers.append("\r\n");

        out.write(headers.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!headOnly && bodyBytes.length > 0) {
            out.write(bodyBytes);
        }
        out.flush();
    }

    public static void writeFile(
            OutputStream out,
            DownloadFileDescriptor descriptor,
            boolean headOnly) throws IOException {
        Path filePath = Path.of(descriptor.storedPath());
        long length = Files.size(filePath);
        String contentType = (descriptor.contentType() != null && !descriptor.contentType().isBlank())
                ? descriptor.contentType()
                : "application/octet-stream";
        String safeFileName = sanitizeDispositionFilename(descriptor.originalName());

        StringBuilder headers = new StringBuilder();
        headers.append("HTTP/1.1 200 OK\r\n");
        headers.append("Server: ShareWithUs-HTTP/1.1\r\n");
        headers.append("Content-Type: ").append(contentType).append("\r\n");
        headers.append("Content-Length: ").append(length).append("\r\n");
        headers.append("Content-Disposition: attachment; filename=\"").append(safeFileName).append("\"\r\n");
        headers.append("Cache-Control: no-store\r\n");
        headers.append("Connection: close\r\n\r\n");

        out.write(headers.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!headOnly) {
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            try (InputStream fileIn = Files.newInputStream(filePath)) {
                int read;
                while ((read = fileIn.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }
        }
        out.flush();
    }

    public static String sanitizeDispositionFilename(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            return "download.bin";
        }
        String baseName = Path.of(originalName).getFileName().toString();
        String sanitized = baseName.replaceAll("[\\r\\n\"\\\\/]", "_").trim();
        return sanitized.isEmpty() ? "download.bin" : sanitized;
    }
}
