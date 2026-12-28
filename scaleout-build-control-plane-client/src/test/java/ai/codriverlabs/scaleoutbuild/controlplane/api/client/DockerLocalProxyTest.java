/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.controlplane.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.Test;

class DockerLocalProxyTest {

    @Test
    void tunnelsRawDockerBytesOverWebSocket() throws Exception {
        WebSocketServer server = new WebSocketServer(new InetSocketAddress("127.0.0.1", 0)) {
            @Override
            public void onOpen(WebSocket webSocket, ClientHandshake handshake) {
                // No-op.
            }

            @Override
            public void onClose(WebSocket webSocket, int code, String reason, boolean remote) {
                // No-op.
            }

            @Override
            public void onMessage(WebSocket webSocket, String message) {
                webSocket.send(message);
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteBuffer message) {
                byte[] bytes = new byte[message.remaining()];
                message.get(bytes);
                webSocket.send(bytes);
            }

            @Override
            public void onError(WebSocket webSocket, Exception exception) {
                // No-op.
            }

            @Override
            public void onStart() {
                // No-op.
            }
        };
        server.start();
        for (int i = 0; i < 100 && server.getPort() == 0; i++) {
            Thread.sleep(10);
        }
        try (DockerLocalProxy proxy = new DockerLocalProxy(
                "http://127.0.0.1:" + server.getPort(), () -> "session-token")) {
            proxy.start();
            assertThat(proxy.dockerHost()).startsWith("tcp://127.0.0.1:");
            try (Socket client = new Socket("127.0.0.1", proxy.port())) {
                client.setSoTimeout(5000);
                OutputStream output = client.getOutputStream();
                output.write("docker-upgrade-payload".getBytes(StandardCharsets.UTF_8));
                output.flush();
                InputStream input = client.getInputStream();
                byte[] echoed = input.readNBytes("docker-upgrade-payload".length());
                assertThat(new String(echoed, StandardCharsets.UTF_8))
                        .isEqualTo("docker-upgrade-payload");
            }
        } finally {
            server.stop(0);
        }
    }
}
