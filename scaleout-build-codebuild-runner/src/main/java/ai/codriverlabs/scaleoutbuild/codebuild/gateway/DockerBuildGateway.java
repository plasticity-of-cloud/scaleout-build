/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import ai.codriverlabs.scaleoutbuild.codebuild.gateway.DockerSessionStore.DockerSession;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A small streaming Docker Engine API gateway.
 *
 * <p>The public URL has the form
 * {@code tcp://docker.example.com:443/<deployment-token>/<session-id>}. Docker's client preserves
 * the path portion of {@code DOCKER_HOST}, so a normal {@code docker build} needs no wrapper and no
 * custom HTTP headers:
 *
 * <pre>
 * export DOCKER_HOST=tcp://docker.example.com:443/&lt;token&gt;/&lt;session&gt;
 * export DOCKER_TLS_VERIFY=1
 * docker build -t registry.example.com/app:tag .
 * </pre>
 *
 * <p>The gateway terminates Docker's TCP connection, authenticates the deployment token, starts or
 * reuses the session's dedicated MicroVM, and relays bytes to that VM's private {@code dockerd}.
 * It deliberately does not buffer request bodies: Docker build contexts stream straight through.
 */
public final class DockerBuildGateway implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(DockerBuildGateway.class.getName());
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final boolean DEBUG = Boolean.parseBoolean(
            System.getenv("SCALEOUT_DOCKER_GATEWAY_DEBUG"));
    private static final Set<String> ALLOWED_RESOURCES = Set.of(
            "_ping", "version", "info", "build", "session", "grpc", "images",
            "auth", "distribution", "system");

    private final DockerGatewayConfig config;
    private final String deploymentToken;
    private final DockerSessionStore sessions;
    private final DockerBackend backend;
    private final java.util.Map<String, SessionBinding> clientBindings =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService connections = Executors.newCachedThreadPool(
            runnable -> daemonThread(runnable, "docker-gateway-connection"));
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(
            runnable -> daemonThread(runnable, "docker-gateway-reaper"));
    private final CountDownLatch stopped = new CountDownLatch(1);

    private java.net.ServerSocket serverSocket;
    private Thread acceptThread;

    public DockerBuildGateway(DockerGatewayConfig config, String deploymentToken,
                              DockerSessionStore sessions, DockerBackend backend) {
        if (config == null) {
            throw new IllegalArgumentException("config");
        }
        if (deploymentToken == null || deploymentToken.isBlank()) {
            throw new IllegalArgumentException("deploymentToken");
        }
        if (sessions == null) {
            throw new IllegalArgumentException("sessions");
        }
        if (backend == null) {
            throw new IllegalArgumentException("backend");
        }
        this.config = config;
        this.deploymentToken = deploymentToken;
        this.sessions = sessions;
        this.backend = backend;
    }

    /** Binds the listener and starts accepting. Returns immediately. */
    public void start() throws IOException {
        serverSocket = new java.net.ServerSocket();
        serverSocket.bind(new InetSocketAddress(config.port()));
        acceptThread = new Thread(this::acceptLoop, "docker-gateway-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        reaper.scheduleWithFixedDelay(this::reapExpiredSessions, 60, 60, TimeUnit.SECONDS);
        LOG.log(System.Logger.Level.INFO,
                "Docker build gateway listening on port " + config.port());
    }

    /** Blocks until the JVM is shut down. */
    public void await() throws InterruptedException {
        stopped.await();
    }

    @Override
    public void close() {
        stopped.countDown();
        reaper.shutdownNow();
        connections.shutdownNow();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // Shutdown.
            }
        }
        backend.close();
        sessions.close();
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                connections.execute(() -> handle(socket));
            } catch (IOException e) {
                if (!serverSocket.isClosed()) {
                    LOG.log(System.Logger.Level.WARNING, "Docker gateway accept failed", e);
                }
            }
        }
    }

    private void handle(Socket client) {
        try (client) {
            PushbackInputStream rawInput = new PushbackInputStream(client.getInputStream(), 16);
            String clientIp = proxyClientIp(client, rawInput);
            BufferedInputStream input = new BufferedInputStream(rawInput, BUFFER_BYTES);
            OutputStream output = client.getOutputStream();
            client.setSoTimeout(15_000);
            Request request = Request.read(input);
            client.setSoTimeout(0);
            if (request == null) {
                return;
            }
            if ("/healthz".equals(request.path()) || "/".equals(request.path())) {
                respond(output, 200, "OK", "text/plain");
                return;
            }

            if (DEBUG) {
                System.err.println("docker-gateway raw " + request.method() + " "
                        + (PathAddress.isBuildKitHijack(request.path())
                                ? request.target() : "<authenticated session>")
                        + " host=" + request.header("host")
                        + " connection=" + request.header("connection")
                        + " upgrade=" + request.header("upgrade"));
            }

            PathAddress address;
            if (PathAddress.isBuildKitHijack(request.path())) {
                SessionBinding binding = clientBindings.get(clientIp);
                if (binding == null) {
                    respond(output, 400,
                            "{\"message\":\"BuildKit hijack request has no Docker session; "
                                    + "run a normal Docker command first or use DOCKER_BUILDKIT=0\"}",
                            "application/json");
                    return;
                }
                address = PathAddress.forHijack(binding.token(), binding.sessionId(),
                        request.target());
            } else {
                address = PathAddress.parse(request.target(), deploymentToken);
                if (address.error() != null) {
                    respond(output, address.status(), address.error(), "application/json");
                    return;
                }
                SessionBinding existing = clientBindings.get(clientIp);
                long now = System.currentTimeMillis() / 1000L;
                if (existing != null && existing.activeHijacks().get() > 0
                        && !existing.matches(address.token(), address.sessionId())) {
                    respond(output, 409,
                            "{\"message\":\"another Docker build is active from this client IP\"}",
                            "application/json");
                    return;
                }
                if (existing == null
                        || !existing.matches(address.token(), address.sessionId())) {
                    clientBindings.put(clientIp,
                            new SessionBinding(address.token(), address.sessionId(), now));
                } else {
                    existing.lastSeen = now;
                }
            }
            if (DEBUG) {
                System.err.println("docker-gateway request " + request.method() + " "
                        + address.remainderPath() + " upgrade=" + request.isUpgrade()
                        + " connection=" + request.header("connection")
                        + " upgrade-header=" + request.header("upgrade"));
            }
            if (!isAllowed(address.remainderPath())) {
                respond(output, 404,
                        "{\"message\":\"Scaleout Docker gateway supports build/push operations only\"}",
                        "application/json");
                return;
            }

            SessionBinding activeHijack = null;
            if (PathAddress.isBuildKitHijack(request.path())) {
                activeHijack = clientBindings.get(clientIp);
                if (activeHijack != null) {
                    activeHijack.activeHijacks().incrementAndGet();
                }
            }
            try {
                String sessionKey = sessionKey(address.token(), address.sessionId());
                DockerSession session;
                String upstreamToken;
                try {
                    session = backend.ensureSession(sessionKey);
                    sessions.touch(session.sessionKey(),
                            System.currentTimeMillis() / 1000L + config.idleSessionSeconds());
                    upstreamToken = backend.upstreamToken(session);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "Failed to start Docker session", e);
                    respond(output, 502,
                            "{\"message\":\"failed to start remote Docker daemon: "
                                    + jsonEscape(safeMessage(e)) + "\"}",
                            "application/json");
                    return;
                }

                URI upstreamUri = URI.create(normalizeEndpoint(session.endpoint()));
                try (Socket upstream = openUpstream(upstreamUri)) {
                    relay(client, input, output, upstream, request, address, upstreamToken,
                            authority(upstreamUri));
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.WARNING, "Docker session relay failed: "
                            + safeMessage(e));
                }
            } finally {
                if (activeHijack != null) {
                    activeHijack.activeHijacks().decrementAndGet();
                }
            }
        } catch (EOFException ignored) {
            // A health checker or Docker client opened and closed a connection without a request.
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Docker gateway connection failed", e);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Docker gateway request failed", e);
        }
    }

    private void relay(Socket client, InputStream clientInput, OutputStream clientOutput,
                       Socket upstream, Request request, PathAddress address,
                       String upstreamToken, String upstreamAuthority) throws IOException {
        OutputStream upstreamOutput = upstream.getOutputStream();
        InputStream upstreamInput = upstream.getInputStream();
        boolean upgrade = request.isUpgrade();

        StringBuilder head = new StringBuilder(1024);
        head.append(request.method()).append(' ')
                .append(address.remainderTarget()).append(' ')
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
        head.append("Host: ").append(upstreamAuthority).append("\r\n");
        if (upgrade) {
            head.append("Connection: Upgrade\r\n");
            String upgradeProtocol = request.header("upgrade");
            if (upgradeProtocol != null) {
                head.append("Upgrade: ").append(upgradeProtocol).append("\r\n");
            }
        } else {
            // Force one Docker request per upstream connection. That lets us inject the
            // short-lived MicroVM credential on every request without parsing response framing.
            head.append("Connection: close\r\n");
        }
        if (upstreamToken != null && !upstreamToken.isBlank()) {
            head.append("X-aws-proxy-auth: ").append(upstreamToken).append("\r\n");
            head.append("X-aws-proxy-port: 8080\r\n");
        }
        head.append("\r\n");
        upstreamOutput.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        upstreamOutput.flush();

        Thread upstreamPump = new Thread(() -> {
            try {
                copy(clientInput, upstreamOutput);
                upstreamOutput.flush();
            } catch (IOException ignored) {
                // The other half closes the connection.
            }
        }, "docker-gateway-upstream");
        upstreamPump.setDaemon(true);
        upstreamPump.start();
        copy(upstreamInput, clientOutput);
        clientOutput.flush();
        try {
            client.shutdownInput();
        } catch (IOException ignored) {
            // Best effort wake-up for the upstream pump.
        }
        try {
            upstream.close();
        } catch (IOException ignored) {
            // The caller closes both sockets.
        }
    }

    private Socket openUpstream(URI uri) throws IOException {
        String scheme = uri.getScheme() == null ? "https" : uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null || host.isBlank()) {
            throw new IOException("invalid Docker upstream endpoint");
        }
        if ("http".equalsIgnoreCase(scheme)) {
            Socket socket = new Socket();
            socket.connect(new InetSocketAddress(host, port < 0 ? 80 : port), 10_000);
            return socket;
        }
        if (!"https".equalsIgnoreCase(scheme)) {
            throw new IOException("unsupported Docker upstream scheme " + scheme);
        }
        SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
        socket.connect(new InetSocketAddress(host, port < 0 ? 443 : port), 10_000);
        javax.net.ssl.SSLParameters parameters = socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        socket.startHandshake();
        return socket;
    }

    private static boolean isAllowed(String remainderPath) {
        String path = remainderPath == null ? "" : remainderPath;
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        String[] segments = path.split("/");
        int index = 0;
        while (index < segments.length && segments[index].isEmpty()) {
            index++;
        }
        if (index < segments.length && segments[index].matches("v\\d+\\.\\d+")) {
            index++;
        }
        if (index >= segments.length) {
            return true;
        }
        return ALLOWED_RESOURCES.contains(segments[index]);
    }

    private static String sessionKey(String token, String sessionId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(token.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(sessionId.getBytes(StandardCharsets.UTF_8));
            byte[] hash = digest.digest();
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                hex.append(Character.forDigit((value >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(value & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    private void reapExpiredSessions() {
        long now = System.currentTimeMillis() / 1000L;
        try {
            for (DockerSession session : sessions.expired(now)) {
                LOG.log(System.Logger.Level.INFO,
                        "Reaping expired Docker session " + session.sessionKey());
                backend.terminate(session);
                sessions.delete(session.sessionKey());
            }
            long bindingCutoff = now - config.maxSessionSeconds();
            clientBindings.values().removeIf(binding -> binding.lastSeen() < bindingCutoff);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Docker session reaper failed", e);
        }
    }

    private static void respond(OutputStream output, int status, String body,
                                String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = switch (status) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 404 -> "Not Found";
            case 502 -> "Bad Gateway";
            default -> "Error";
        };
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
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

    private static String proxyClientIp(Socket socket, PushbackInputStream input) throws IOException {
        byte[] signature = new byte[] {
                0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A
        };
        byte[] prefix = input.readNBytes(signature.length);
        if (prefix.length < signature.length) {
            if (prefix.length > 0) {
                input.unread(prefix);
            }
            return socket.getInetAddress().getHostAddress();
        }
        for (int i = 0; i < signature.length; i++) {
            if (prefix[i] != signature[i]) {
                input.unread(prefix);
                return socket.getInetAddress().getHostAddress();
            }
        }

        byte[] fixed = input.readNBytes(4);
        if (fixed.length < 4) {
            throw new EOFException("truncated PROXY protocol header");
        }
        if ((fixed[0] & 0xF0) != 0x20) {
            throw new IOException("unsupported PROXY protocol version");
        }
        if ((fixed[0] & 0x0F) == 0) {
            // LOCAL command: health checks or an explicitly local connection.
            return socket.getInetAddress().getHostAddress();
        }
        int length = ((fixed[2] & 0xFF) << 8) | (fixed[3] & 0xFF);
        byte[] address = input.readNBytes(length);
        if (address.length < length) {
            throw new EOFException("truncated PROXY protocol address");
        }
        int family = fixed[1] & 0xFF;
        if (family == 0x11 && length >= 12) { // TCP over IPv4
            byte[] ipv4 = new byte[4];
            System.arraycopy(address, 0, ipv4, 0, 4);
            return java.net.InetAddress.getByAddress(ipv4).getHostAddress();
        }
        if (family == 0x21 && length >= 36) { // TCP over IPv6
            byte[] ipv6 = new byte[16];
            System.arraycopy(address, 0, ipv6, 0, 16);
            return java.net.InetAddress.getByAddress(ipv6).getHostAddress();
        }
        return socket.getInetAddress().getHostAddress();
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
                           List<Header> headers, String path) {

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
            String text = head.toString(StandardCharsets.ISO_8859_1);
            String[] lines = text.split("\\r\\n");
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
                if (colon <= 0) {
                    continue;
                }
                headers.add(new Header(line.substring(0, colon).trim(),
                        line.substring(colon + 1).trim()));
            }
            String target = requestLine[1];
            String path = target;
            int query = path.indexOf('?');
            if (query >= 0) {
                path = path.substring(0, query);
            }
            return new Request(requestLine[0], target, requestLine[2], headers, path);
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

    private static final class SessionBinding {
        final String token;
        final String sessionId;
        volatile long lastSeen;
        final java.util.concurrent.atomic.AtomicInteger activeHijacks =
                new java.util.concurrent.atomic.AtomicInteger();

        SessionBinding(String token, String sessionId, long lastSeen) {
            this.token = token;
            this.sessionId = sessionId;
            this.lastSeen = lastSeen;
        }

        boolean matches(String candidateToken, String candidateSessionId) {
            return token.equals(candidateToken) && sessionId.equals(candidateSessionId);
        }

        String token() {
            return token;
        }

        String sessionId() {
            return sessionId;
        }

        long lastSeen() {
            return lastSeen;
        }

        java.util.concurrent.atomic.AtomicInteger activeHijacks() {
            return activeHijacks;
        }
    }

    private record PathAddress(String token, String sessionId, String remainder,
                               String error, int status) {

        static boolean isBuildKitHijack(String path) {
            return "/grpc".equals(path) || "/session".equals(path);
        }

        static PathAddress forHijack(String token, String sessionId, String target) {
            return new PathAddress(token, sessionId, target, null, 200);
        }

        static PathAddress parse(String path, String deploymentToken) {
            if (path == null || path.isEmpty() || path.charAt(0) != '/') {
                return new PathAddress(null, null, null,
                        "{\"message\":\"missing Scaleout Docker session path\"}", 401);
            }
            String[] parts = path.substring(1).split("/", 3);
            if (parts.length < 2) {
                return new PathAddress(null, null, null,
                        "{\"message\":\"invalid Scaleout Docker session path\"}", 401);
            }
            String token = parts[0];
            String sessionId = parts[1];
            if (!constantTimeEquals(token, deploymentToken)) {
                return new PathAddress(null, null, null,
                        "{\"message\":\"invalid Scaleout Docker token\"}", 401);
            }
            if (!sessionId.matches("[A-Za-z0-9_-]{8,128}")) {
                return new PathAddress(null, null, null,
                        "{\"message\":\"invalid Docker session id\"}", 400);
            }
            String remainder = parts.length == 2 ? "/" : "/" + parts[2];
            return new PathAddress(token, sessionId, remainder, null, 200);
        }

        String remainderPath() {
            int query = remainder.indexOf('?');
            return query < 0 ? remainder : remainder.substring(0, query);
        }

        String remainderTarget() {
            return remainder;
        }

        private static boolean constantTimeEquals(String supplied, String expected) {
            return MessageDigest.isEqual(
                    supplied.getBytes(StandardCharsets.UTF_8),
                    expected.getBytes(StandardCharsets.UTF_8));
        }
    }
}