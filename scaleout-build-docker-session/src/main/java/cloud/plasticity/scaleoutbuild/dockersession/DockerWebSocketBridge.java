/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

/**
 * In-guest bridge from Lambda MicroVM WebSocket ingress to dockerd's Unix socket.
 *
 * <p>Lambda MicroVM ingress terminates TLS and forwards WebSocket frames to this process. It does
 * not preserve arbitrary HTTP/1.1 {@code Upgrade} headers, which Docker uses for exec, attach, and
 * BuildKit sessions. A WebSocket is a byte stream as far as the Docker CLI is concerned, so this
 * bridge restores the complete Docker protocol, including hijacked connections.
 *
 * <p>The listener is reachable only through the authenticated MicroVM ingress. Docker's own TCP
 * listener is disabled; the only path to the daemon is this bridge and the local Unix socket.
 */
public final class DockerWebSocketBridge {

    private DockerWebSocketBridge() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        String socketPath = args.length > 1 ? args[1] : "/var/run/docker.sock";
        BridgeServer server = new BridgeServer(new InetSocketAddress("0.0.0.0", port), socketPath);
        server.setReuseAddr(true);
        server.start();
        System.out.println("Docker WebSocket bridge listening on " + port + " -> " + socketPath);
        Thread.currentThread().join();
    }

    private static final class BridgeServer extends WebSocketServer {
        private final String socketPath;
        private final Map<WebSocket, SocketChannel> channels = new ConcurrentHashMap<>();

        private BridgeServer(InetSocketAddress address, String socketPath) {
            super(address);
            this.socketPath = socketPath;
        }

        @Override
        public void onOpen(WebSocket webSocket, ClientHandshake handshake) {
            try {
                SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                channel.connect(UnixDomainSocketAddress.of(socketPath));
                channels.put(webSocket, channel);
                Thread.ofVirtual().name("docker-bridge-reader").start(() -> readDocker(webSocket, channel));
            } catch (IOException e) {
                webSocket.close(1011, "dockerd unavailable");
            }
        }

        @Override
        public void onMessage(WebSocket webSocket, String message) {
            writeDocker(webSocket, ByteBuffer.wrap(message.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }

        @Override
        public void onMessage(WebSocket webSocket, ByteBuffer message) {
            writeDocker(webSocket, message);
        }

        @Override
        public void onClose(WebSocket webSocket, int code, String reason, boolean remote) {
            close(webSocket);
        }

        @Override
        public void onError(WebSocket webSocket, Exception exception) {
            if (webSocket != null) {
                close(webSocket);
            }
        }

        @Override
        public void onStart() {
            // No readiness dependency: dockerd is started before this process by the entrypoint.
        }

        private void writeDocker(WebSocket webSocket, ByteBuffer bytes) {
            SocketChannel channel = channels.get(webSocket);
            if (channel == null || !channel.isOpen()) {
                return;
            }
            try {
                synchronized (channel) {
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                }
            } catch (IOException e) {
                close(webSocket);
            }
        }

        private void readDocker(WebSocket webSocket, SocketChannel channel) {
            ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
            try {
                while (channel.read(buffer) >= 0) {
                    buffer.flip();
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    buffer.clear();
                    if (webSocket.isOpen()) {
                        webSocket.send(bytes);
                    } else {
                        break;
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // The connection ended on either side.
            } finally {
                webSocket.close();
                close(webSocket);
            }
        }

        private void close(WebSocket webSocket) {
            SocketChannel channel = channels.remove(webSocket);
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // Already closed.
                }
            }
        }
    }
}
