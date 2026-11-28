package com.sharewithus.gateway;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Hand-built HTTP/1.1 request line and header parser with strict size bounds.
 */
public final class HttpRequestParser {

    public static final int MAX_HEADER_BYTES = 16_384;

    public static class BadRequestException extends RuntimeException {
        public BadRequestException(String message) {
            super(message);
        }
    }

    private HttpRequestParser() {
    }

    public static HttpRequest parse(InputStream in) throws IOException {
        int[] totalBytesRead = {0};
        String requestLine = readLine(in, totalBytesRead);
        if (requestLine == null || requestLine.isEmpty()) {
            throw new BadRequestException("Empty HTTP request line.");
        }

        String[] parts = requestLine.split(" ");
        if (parts.length != 3) {
            throw new BadRequestException("Malformed HTTP request line.");
        }

        String method = parts[0].trim().toUpperCase(Locale.ROOT);
        String rawTarget = parts[1].trim();
        String version = parts[2].trim().toUpperCase(Locale.ROOT);

        if (method.isEmpty() || !rawTarget.startsWith("/") || !version.startsWith("HTTP/1.")) {
            throw new BadRequestException("Unsupported HTTP request target or version.");
        }

        Map<String, String> headers = new LinkedHashMap<>();
        while (true) {
            String line = readLine(in, totalBytesRead);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new BadRequestException("Malformed HTTP header line.");
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            headers.put(name, value);
        }

        int qIndex = rawTarget.indexOf('?');
        String rawPath = qIndex >= 0 ? rawTarget.substring(0, qIndex) : rawTarget;
        String path = URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
        String rawQuery = qIndex >= 0 ? rawTarget.substring(qIndex + 1) : "";
        Map<String, String> queryParams = parseQueryParams(rawQuery);

        return new HttpRequest(
                method,
                path,
                version,
                Collections.unmodifiableMap(queryParams),
                Collections.unmodifiableMap(headers)
        );
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String val = eq >= 0 ? pair.substring(eq + 1) : "";
            String decodedKey = URLDecoder.decode(key, StandardCharsets.UTF_8);
            String decodedVal = URLDecoder.decode(val, StandardCharsets.UTF_8);
            params.put(decodedKey, decodedVal);
        }
        return params;
    }

    private static String readLine(InputStream in, int[] totalBytesRead) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            totalBytesRead[0]++;
            if (totalBytesRead[0] > MAX_HEADER_BYTES) {
                throw new BadRequestException("HTTP headers exceed maximum allowed size.");
            }
            if (b == '\n') {
                byte[] bytes = buffer.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            buffer.write(b);
        }
        if (buffer.size() == 0) {
            return null;
        }
        return buffer.toString(StandardCharsets.ISO_8859_1);
    }
}
