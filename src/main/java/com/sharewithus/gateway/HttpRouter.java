package com.sharewithus.gateway;

import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Extensible HTTP/1.1 path & method router designed to accommodate future browser client assets.
 */
public class HttpRouter {

    private record RouteEntry(Set<String> allowedMethods, HttpRouteHandler handler) {}

    private final Map<String, RouteEntry> exactRoutes = new LinkedHashMap<>();

    public void registerExact(String path, Set<String> allowedMethods, HttpRouteHandler handler) {
        exactRoutes.put(path, new RouteEntry(Set.copyOf(allowedMethods), handler));
    }

    public void dispatch(HttpRequest request, OutputStream out) throws IOException {
        boolean headOnly = "HEAD".equals(request.method());
        RouteEntry entry = exactRoutes.get(request.path());
        if (entry == null) {
            HttpResponseWriter.writeText(out, 404, "Not Found", "404 Not Found", null, headOnly);
            return;
        }
        if (!entry.allowedMethods().contains(request.method())) {
            String allowHeader = String.join(", ", entry.allowedMethods().stream().sorted().toList());
            HttpResponseWriter.writeText(
                    out,
                    405,
                    "Method Not Allowed",
                    "405 Method Not Allowed",
                    Map.of("Allow", allowHeader),
                    headOnly
            );
            return;
        }
        entry.handler().handle(request, out);
    }
}
