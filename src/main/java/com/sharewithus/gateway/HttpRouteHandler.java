package com.sharewithus.gateway;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Handler for a single HTTP route inside HttpRouter.
 */
@FunctionalInterface
public interface HttpRouteHandler {

    void handle(HttpRequest request, OutputStream responseOut) throws IOException;
}
