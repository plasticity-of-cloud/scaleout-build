/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.controlplane.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DockerLocalProxyTest {

    @Test
    void relaysDockerHttpAndAddsOnlyTheMicrovmAuthenticationHeaders() throws Exception {
        AtomicReference<String> token = new AtomicReference<>();
        AtomicReference<String> port = new AtomicReference<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/_ping", exchange -> {
            token.set(exchange.getRequestHeaders().getFirst("X-aws-proxy-auth"));
            port.set(exchange.getRequestHeaders().getFirst("X-aws-proxy-port"));
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        try (DockerLocalProxy proxy = new DockerLocalProxy(
                "http://127.0.0.1:" + upstream.getAddress().getPort(), () -> "session-token")) {
            proxy.start();
            try (Socket client = new Socket("127.0.0.1", proxy.port())) {
                OutputStream output = client.getOutputStream();
                output.write(("GET /_ping HTTP/1.1\r\nHost: local\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                output.flush();
                String response = new String(readAll(client.getInputStream()), StandardCharsets.ISO_8859_1);
                assertThat(response).startsWith("HTTP/1.1 200").endsWith("OK");
            }
        } finally {
            upstream.stop(0);
        }
        assertThat(token.get()).isEqualTo("session-token");
        assertThat(port.get()).isEqualTo("8080");
    }

    private static byte[] readAll(InputStream input) throws Exception {
        return input.readAllBytes();
    }
}
