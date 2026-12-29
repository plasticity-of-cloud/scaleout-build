/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.controlplane.api.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Loopback Docker API tunnel for a dedicated remote MicroVM.
 *
 * <p>The Docker CLI is configured with {@code DOCKER_HOST=tcp://127.0.0.1:<random-port>}. Each
 * accepted TCP connection is carried as a binary WebSocket to the MicroVM's authenticated HTTPS
 * ingress, where the VM-side bridge writes the bytes to dockerd's Unix socket. This preserves
 * Docker's HTTP/1.1 hijack protocol, which the Lambda ingress does not forward: raw {@code
 * Upgrade: tcp} or {@code h2c} requests arrive at dockerd without the upgrade headers and fail.
 *
 * <p>The WebSocket itself uses the Lambda MicroVM proxy's normal authenticated TLS ingress. The
 * token is scoped to port 8080, which is also the ingress default target port, so no additional
 * port subprotocol is needed. The Docker CLI never sees this token.
 */
public final class DockerLocalProxy implements AutoCloseable {

    private static final int BUFFER_BYTES = 64 * 1024;

    private final URI endpoint;
    private final Supplier<String> tokenSupplier;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    private final ExecutorService connections = Executors.newCachedThreadPool(
            runnable -> daemonThread(runnable, "scaleout-docker-proxy-connection"));
    private java.net.ServerSocket serverSocket;
    private Thread acceptThread;

    public DockerLocalProxy(String endpoint, Supplier<String> tokenSupplier) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("endpoint");
        }
        if (tokenSupplier == null) {
            throw new IllegalArgumentException("tokenSupplier");
        }
        this.endpoint = URI.create(webSocketEndpoint(endpoint));
        this.tokenSupplier = tokenSupplier;
    }

    /** Binds an ephemeral loopback port and starts accepting. */
    public void start() throws IOException {
        serverSocket = new java.net.ServerSocket();
        serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
        acceptThread = new Thread(this::acceptLoop, "scaleout-docker-proxy-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /** The value to put in {@code DOCKER_HOST}. */
    public String dockerHost() {
        if (serverSocket == null) {
            throw new IllegalStateException("proxy has not been started");
        }
        return "tcp://127.0.0.1:" + serverSocket.getLocalPort();
    }

    public int port() {
        if (serverSocket == null) {
            throw new IllegalStateException("proxy has not been started");
        }
        return serverSocket.getLocalPort();
    }

    @Override
    public void close() {
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // Shutdown.
            }
        }
        connections.shutdownNow();
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                connections.execute(() -> handle(socket));
            } catch (IOException e) {
                if (!serverSocket.isClosed()) {
                    System.getLogger(DockerLocalProxy.class.getName())
                            .log(System.Logger.Level.WARNING, "Docker proxy accept failed", e);
                }
            }
        }
    }

    private void handle(Socket client) {
        try (client) {
            String token = tokenSupplier.get();
            if (token == null || token.isBlank()) {
                return;
            }
            OutputStream output = client.getOutputStream();
            Object outputLock = new Object();
            WebSocket.Listener listener = new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    webSocket.request(1);
                }

                @Override
                public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data,
                                                   boolean last) {
                    write(output, outputLock, data);
                    webSocket.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data,
                                                 boolean last) {
                    write(output, outputLock,
                            ByteBuffer.wrap(data.toString().getBytes(StandardCharsets.UTF_8)));
                    webSocket.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode,
                                                  String reason) {
                    try {
                        client.close();
                    } catch (IOException ignored) {
                        // Peer already closed.
                    }
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    try {
                        client.close();
                    } catch (IOException ignored) {
                        // Peer already closed.
                    }
                }
            };
            WebSocket webSocket;
            try {
                webSocket = httpClient.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(20))
                        .header("X-aws-proxy-auth", token)
                        .header("X-aws-proxy-port", "8080")
                        .buildAsync(endpoint, listener)
                        .get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                return;
            }
            pumpToWebSocket(client, webSocket);
        } catch (IOException | RuntimeException ignored) {
            // A malformed or aborted local connection must not affect other Docker commands.
        }
    }

    private static void pumpToWebSocket(Socket client, WebSocket webSocket) {
        try (InputStream input = client.getInputStream()) {
            byte[] buffer = new byte[BUFFER_BYTES];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    webSocket.sendBinary(ByteBuffer.wrap(buffer, 0, read), true).join();
                }
            }
            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "client closed").join();
        } catch (IOException | RuntimeException ignored) {
            webSocket.abort();
        }
    }

    private static void write(OutputStream output, Object lock, ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        try {
            synchronized (lock) {
                output.write(bytes);
                output.flush();
            }
        } catch (IOException ignored) {
            // The client went away; the bridge closes its side and the socket.
        }
    }

    static String webSocketEndpoint(String endpoint) {
        String value = endpoint.trim();
        if (value.startsWith("https://")) {
            return "wss://" + value.substring("https://".length());
        }
        if (value.startsWith("http://")) {
            return "ws://" + value.substring("http://".length());
        }
        if (!value.startsWith("wss://") && !value.startsWith("ws://")) {
            return "wss://" + value;
        }
        return value;
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
