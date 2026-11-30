package com.sharewithus.gateway;

import java.util.Map;

/**
 * Parsed HTTP/1.1 request representation for the raw ServerSocket gateway.
 */
public record HttpRequest(
        String method,
        String path,
        String httpVersion,
        Map<String, String> queryParams,
        Map<String, String> headers
) {
}
