/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.controlplane.api.client;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Loopback Docker API proxy for a dedicated remote MicroVM.
 *
 * <p>This is the non-Maven and Maven-shared data path. The Docker CLI is configured with
 * {@code DOCKER_HOST=tcp://127.0.0.1:<random-port>}; the proxy adds the MicroVM's AWS-issued
 * authentication headers and relays bytes to its HTTPS ingress. No public gateway, NLB, ACM
 * certificate, deployment token, or client-IP session binding is involved.
 *
 * <p>Because the proxy is local and session-scoped, BuildKit's unversioned {@code /grpc} and
 * {@code /session} hijack requests are forwarded like any other connection. The proxy is also the
 * place to refresh the short-lived MicroVM token without restarting the Docker CLI.
 */
public final class DockerLocalProxy implements AutoCloseable {

    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int BUFFER_BYTES = 64 * 1024;

    private final URI endpoint;
    private final Supplier<String> tokenSupplier;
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
        this.endpoint = URI.create(normalizeEndpoint(endpoint));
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
                    // The accept loop is best-effort; a closed listener is normal shutdown.
                    System.getLogger(DockerLocalProxy.class.getName())
                            .log(System.Logger.Level.WARNING, "Docker proxy accept failed", e);
                }
            }
        }
    }

    private void handle(Socket client) {
        try (client) {
            BufferedInputStream input = new BufferedInputStream(client.getInputStream(), BUFFER_BYTES);
            OutputStream output = client.getOutputStream();
            client.setSoTimeout(15_000);
            Request request = Request.read(input);
            client.setSoTimeout(0);
            if (request == null) {
                return;
            }
            String token;
            try {
                token = tokenSupplier.get();
            } catch (RuntimeException e) {
                respond(output, 502, "{\"message\":\"failed to refresh Docker session: "
                        + jsonEscape(safeMessage(e)) + "\"}");
                return;
            }
            if (token == null || token.isBlank()) {
                respond(output, 502, "{\"message\":\"Docker session has no token\"}");
                return;
            }
            try (Socket upstream = openUpstream()) {
                relay(input, output, upstream, request, token);
            } catch (IOException e) {
                // The Docker CLI reports the connection failure; do not leak tokens in logs.
            }
        } catch (EOFException ignored) {
            // A client opened and closed a connection without sending a request.
        } catch (IOException | RuntimeException ignored) {
            // A malformed/aborted local connection must not affect other Docker commands.
        }
    }

    private void relay(InputStream clientInput, OutputStream clientOutput, Socket upstream,
                       Request request, String token) throws IOException {
        OutputStream upstreamOutput = upstream.getOutputStream();
        InputStream upstreamInput = upstream.getInputStream();
        boolean upgrade = request.isUpgrade();
        String authority = authority(endpoint);

        StringBuilder head = new StringBuilder(1024);
        head.append(request.method()).append(' ').append(request.target()).append(' ')
                .append(request.httpVersion()).append("\r\n");
        for (Header header : request.headers()) {
            String lower = header.name().toLowerCase(Locale.ROOT);
            if (lower.equals("host") || lower.equals("connection")
                    || lower.equals("keep-alive") || lower.equals("proxy-connection")
                    || lower.equals("te") || lower.equals("trailer")
                    || lower.equals("x-aws-proxy-auth") || lower.equals("x-aws-proxy-port")) {
                continue;
            }
            head.append(header.name()).append(": ").append(header.value()).append("\r\n");
        }
        head.append("Host: ").append(authority).append("\r\n");
        if (upgrade) {
            head.append("Connection: Upgrade\r\n");
            String upgradeProtocol = request.header("upgrade");
            if (upgradeProtocol != null) {
                head.append("Upgrade: ").append(upgradeProtocol).append("\r\n");
            }
        } else {
            head.append("Connection: close\r\n");
        }
        head.append("X-aws-proxy-auth: ").append(token).append("\r\n");
        head.append("X-aws-proxy-port: 8080\r\n\r\n");
        upstreamOutput.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        upstreamOutput.flush();

        Thread upstreamPump = new Thread(() -> {
            try {
                copy(clientInput, upstreamOutput);
            } catch (IOException ignored) {
                // The response half closes the connection.
            }
        }, "scaleout-docker-proxy-upstream");
        upstreamPump.setDaemon(true);
        upstreamPump.start();
        copy(upstreamInput, clientOutput);
        clientOutput.flush();
        try {
            upstream.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private Socket openUpstream() throws IOException {
        String scheme = endpoint.getScheme() == null ? "https" : endpoint.getScheme();
        String host = endpoint.getHost();
        int port = endpoint.getPort();
        if (host == null || host.isBlank()) {
            throw new IOException("invalid Docker session endpoint");
        }
        if ("http".equalsIgnoreCase(scheme)) {
            Socket socket = new Socket();
            socket.connect(new InetSocketAddress(host, port < 0 ? 80 : port), 10_000);
            return socket;
        }
        if (!"https".equalsIgnoreCase(scheme)) {
            throw new IOException("unsupported Docker session scheme " + scheme);
        }
        SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
        socket.connect(new InetSocketAddress(host, port < 0 ? 443 : port), 10_000);
        javax.net.ssl.SSLParameters parameters = socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        socket.startHandshake();
        return socket;
    }

    private static void respond(OutputStream output, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 502 ? "Bad Gateway" : "Error";
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        output.write(head.getBytes(StandardCharsets.ISO_8859_1));
        output.write(bytes);
        output.flush();
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[BUFFER_BYTES];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read > 0) {
                output.write(buffer, 0, read);
            }
        }
        output.flush();
    }

    private static String authority(URI uri) {
        String host = uri.getHost();
        int port = uri.getPort();
        boolean defaultPort = port < 0
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443)
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80);
        return defaultPort ? host : host + ":" + port;
    }

    private static String normalizeEndpoint(String endpoint) {
        String value = endpoint.trim();
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://" + value;
        }
        return value;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private record Header(String name, String value) {
    }

    private record Request(String method, String target, String httpVersion,
                           List<Header> headers) {

        static Request read(InputStream input) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            while (head.size() < MAX_HEADER_BYTES) {
                int value = input.read();
                if (value < 0) {
                    if (head.size() == 0) {
                        return null;
                    }
                    throw new EOFException("partial HTTP request");
                }
                head.write(value);
                matched = switch (matched) {
                    case 0 -> value == '\r' ? 1 : 0;
                    case 1 -> value == '\n' ? 2 : (value == '\r' ? 1 : 0);
                    case 2 -> value == '\r' ? 3 : 0;
                    case 3 -> value == '\n' ? 4 : 0;
                    default -> 0;
                };
                if (matched == 4) {
                    break;
                }
            }
            if (head.size() >= MAX_HEADER_BYTES) {
                throw new IOException("HTTP request headers exceed " + MAX_HEADER_BYTES);
            }
            String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\\r\\n");
            if (lines.length == 0) {
                throw new IOException("empty HTTP request");
            }
            String[] requestLine = lines[0].split(" ", 3);
            if (requestLine.length != 3) {
                throw new IOException("malformed HTTP request line");
            }
            List<Header> headers = new ArrayList<>();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    continue;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.add(new Header(line.substring(0, colon).trim(),
                            line.substring(colon + 1).trim()));
                }
            }
            return new Request(requestLine[0], requestLine[1], requestLine[2], headers);
        }

        boolean isUpgrade() {
            String connection = header("connection");
            String upgrade = header("upgrade");
            return upgrade != null && connection != null
                    && connection.toLowerCase(Locale.ROOT).contains("upgrade");
        }

        String header(String name) {
            for (Header header : headers) {
                if (header.name().equalsIgnoreCase(name)) {
                    return header.value();
                }
            }
            return null;
        }
    }
}