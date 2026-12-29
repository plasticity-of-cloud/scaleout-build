/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.controlplane.api.client;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

/**
 * IAM-authorized client for the Docker-session Lambda.
 *
 * <p>The Lambda is a control-plane operation only: it starts a Docker-capable MicroVM and returns
 * its private HTTPS endpoint plus a short-lived, port-scoped token. Docker API traffic never goes
 * through this client or Lambda.
 */
public final class DockerSessionClient implements AutoCloseable {

    /** One local-proxy session. {@code authToken} is null until the MicroVM is ready. */
    public record Session(String sessionId, String endpoint, String authToken,
                          Instant expiresAt, String state) {
    }

    private final LambdaClient lambda;
    private final String functionArn;
    private final ObjectMapper mapper = JsonMapper.builder()
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    public DockerSessionClient(String functionArn, String region) {
        this(functionArn, LambdaClient.builder()
                .region(Region.of(region))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build());
    }

    DockerSessionClient(String functionArn, LambdaClient lambda) {
        if (functionArn == null || functionArn.isBlank()) {
            throw new IllegalArgumentException("functionArn");
        }
        if (lambda == null) {
            throw new IllegalArgumentException("lambda");
        }
        this.functionArn = functionArn;
        this.lambda = lambda;
    }

    /** Starts a dedicated Docker-capable MicroVM. */
    public Session create() {
        return invoke(Map.of("action", "create"));
    }

    /** Refreshes the MicroVM endpoint and its 60-minute ingress token. */
    public Session refresh(String sessionId) {
        requireSessionId(sessionId);
        return invoke(Map.of("action", "refresh", "sessionId", sessionId));
    }

    /** Terminates the session's MicroVM. Idempotent. */
    public void close(String sessionId) {
        requireSessionId(sessionId);
        try {
            invoke(Map.of("action", "close", "sessionId", sessionId));
        } catch (DockerSessionException ignored) {
            // The local proxy closes the session in a finally block; a missing/expired session is
            // already the desired terminal state.
        }
    }

    /**
     * Polls until the MicroVM is running and its dockerd answers through the ingress endpoint.
     * The caller starts the local proxy only after this returns.
     */
    public Session awaitToken(String sessionId, Duration timeout) {
        requireSessionId(sessionId);
        Instant deadline = Instant.now().plus(timeout);
        RuntimeException last = null;
        while (Instant.now().isBefore(deadline)) {
            try {
                Session session = refresh(sessionId);
                if (session.authToken() != null && !session.authToken().isBlank()
                        && ping(session.endpoint(), session.authToken())) {
                    return session;
                }
            } catch (RuntimeException e) {
                last = e;
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DockerSessionException("interrupted while waiting for Docker session", e);
            }
        }
        throw new DockerSessionException(
                "Docker session did not become ready within " + timeout.toSeconds() + "s"
                        + (last == null ? "" : ": " + last.getMessage()), last);
    }

    private static boolean ping(String endpoint, String token) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        try {
            java.util.concurrent.CountDownLatch opened =
                    new java.util.concurrent.CountDownLatch(1);
            java.net.http.WebSocket.Listener listener = new java.net.http.WebSocket.Listener() {
                @Override
                public void onOpen(java.net.http.WebSocket webSocket) {
                    opened.countDown();
                    webSocket.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "ready");
                }
            };
            java.net.http.HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build()
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .header("X-aws-proxy-auth", token)
                    .header("X-aws-proxy-port", "8080")
                    .buildAsync(java.net.URI.create(
                            DockerLocalProxy.webSocketEndpoint(endpoint)), listener)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
            return opened.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException | java.util.concurrent.ExecutionException
                 | java.util.concurrent.TimeoutException e) {
            return false;
        }
    }

    @Override
    public void close() {
        lambda.close();
    }

    private Session invoke(Map<String, Object> payload) {
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new DockerSessionException("failed to serialize Docker session request", e);
        }
        InvokeResponse response;
        try {
            response = lambda.invoke(InvokeRequest.builder()
                    .functionName(functionArn)
                    .invocationType(InvocationType.REQUEST_RESPONSE)
                    .payload(SdkBytes.fromUtf8String(json))
                    .build());
        } catch (RuntimeException e) {
            throw new DockerSessionException("Docker session Lambda invocation failed: "
                    + e.getMessage(), e);
        }
        String body = response.payload() == null ? "" : response.payload().asUtf8String();
        if (response.functionError() != null) {
            throw new DockerSessionException("Docker session Lambda failed: "
                    + errorMessage(body));
        }
        if (response.statusCode() != 200) {
            throw new DockerSessionException(
                    "Docker session Lambda returned HTTP " + response.statusCode() + ": " + body);
        }
        Map<String, Object> map;
        try {
            map = mapper.readValue(body, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            throw new DockerSessionException("invalid Docker session response: " + body, e);
        }
        if (map.containsKey("errorMessage") || map.containsKey("error")) {
            throw new DockerSessionException("Docker session error: "
                    + firstNonBlank(map.get("errorMessage"), map.get("error")));
        }
        return new Session(
                text(map.get("sessionId")),
                text(map.get("endpoint")),
                text(map.get("authToken")),
                instant(map.get("expiresAt")),
                text(map.get("state")));
    }

    private String errorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "unknown error";
        }
        try {
            Map<String, Object> map = mapper.readValue(body,
                    new TypeReference<LinkedHashMap<String, Object>>() {});
            String message = firstNonBlank(map.get("errorMessage"), map.get("error"));
            return message == null ? body : message;
        } catch (Exception ignored) {
            return body;
        }
    }

    private static String firstNonBlank(Object first, Object second) {
        String a = text(first);
        if (a != null && !a.isBlank()) {
            return a;
        }
        return text(second);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Instant instant(Object value) {
        String text = text(value);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void requireSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId");
        }
    }

    /** A Docker-session request failed. */
    public static final class DockerSessionException extends RuntimeException {
        public DockerSessionException(String message) {
            super(message);
        }

        public DockerSessionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}