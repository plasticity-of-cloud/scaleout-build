/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Lifecycle-hook server for the Docker MicroVM image.
 *
 * <p>The entrypoint starts dockerd before this server. The server therefore proves the daemon had a
 * chance to initialize before the image is considered ready, while the Docker API itself remains
 * on port 8080. {@code /run} only acknowledges the platform's lifecycle hook: a Docker session is
 * interactive and is driven through the authenticated ingress proxy, not by a hook payload.
 */
public final class DockerMicrovmHookServer {

    private static final String PREFIX = "/aws/lambda-microvms/runtime/v1/";

    private DockerMicrovmHookServer() {
    }

    public static void main(String[] args) throws IOException {
        int port = args.length == 1 ? Integer.parseInt(args[0]) : 9000;
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext(PREFIX + "ready", DockerMicrovmHookServer::ok);
        server.createContext(PREFIX + "validate", DockerMicrovmHookServer::ok);
        server.createContext(PREFIX + "run", DockerMicrovmHookServer::ok);
        server.start();
    }

    private static void ok(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
