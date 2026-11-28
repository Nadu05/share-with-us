package com.sharewithus.gateway;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Handles GET/HEAD /download?token=<uuid> requests against DownloadTokenService.
 */
@Component
public class DownloadRouteHandler implements HttpRouteHandler {

    private final DownloadTokenService downloadTokenService;

    public DownloadRouteHandler(DownloadTokenService downloadTokenService) {
        this.downloadTokenService = downloadTokenService;
    }

    @Override
    public void handle(HttpRequest request, OutputStream responseOut) throws IOException {
        boolean headOnly = "HEAD".equals(request.method());
        String token = request.queryParams().get("token");
        if (token == null || token.isBlank()) {
            HttpResponseWriter.writeText(
                    responseOut,
                    400,
                    "Bad Request",
                    "Missing required 'token' query parameter.",
                    null,
                    headOnly
            );
            return;
        }

        DownloadTokenService.TokenResolution resolution = downloadTokenService.resolveToken(token);
        switch (resolution) {
            case DownloadTokenService.TokenResolution.Valid valid ->
                    HttpResponseWriter.writeFile(responseOut, valid.descriptor(), headOnly);
            case DownloadTokenService.TokenResolution.Forbidden forbidden ->
                    HttpResponseWriter.writeText(
                            responseOut, 403, "Forbidden", forbidden.reason(), null, headOnly);
            case DownloadTokenService.TokenResolution.NotFound notFound ->
                    HttpResponseWriter.writeText(
                            responseOut, 404, "Not Found", notFound.reason(), null, headOnly);
        }
    }
}
