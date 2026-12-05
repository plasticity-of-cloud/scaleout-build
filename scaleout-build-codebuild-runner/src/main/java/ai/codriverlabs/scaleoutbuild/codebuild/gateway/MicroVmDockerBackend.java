/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import ai.codriverlabs.scaleoutbuild.codebuild.gateway.DockerSessionStore.DockerSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CloudWatchLogging;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.IdlePolicy;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.PortSpecification;
import software.amazon.awssdk.services.lambdamicrovms.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;

/**
 * Starts one Docker-capable MicroVM per client session and mints port-scoped credentials for the
 * gateway's private connection to it.
 *
 * <p>The token is never sent to the Docker client. The client authenticates to the gateway with the
 * deployment's bearer token and a random session id in the path; the gateway authenticates to the
 * MicroVM's HTTP ingress on its behalf.
 */
public final class MicroVmDockerBackend implements DockerBackend {

    private static final System.Logger LOG = System.getLogger(MicroVmDockerBackend.class.getName());
    private static final int DOCKER_PORT = 8080;
    private static final int TOKEN_MINUTES = 60;
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);

    private final LambdaMicrovmsClient microvms;
    private final DockerSessionStore sessions;
    private final DockerGatewayConfig config;
    private final HttpClient http;
    private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();
    private final Map<String, Object> sessionLocks = new ConcurrentHashMap<>();

    public MicroVmDockerBackend(LambdaMicrovmsClient microvms, DockerSessionStore sessions,
                                DockerGatewayConfig config) {
        if (microvms == null) {
            throw new IllegalArgumentException("microvms");
        }
        if (sessions == null) {
            throw new IllegalArgumentException("sessions");
        }
        if (config == null) {
            throw new IllegalArgumentException("config");
        }
        this.microvms = microvms;
        this.sessions = sessions;
        this.config = config;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Override
    public DockerSession ensureSession(String sessionKey) {
        Optional<DockerSession> existing = sessions.find(sessionKey);
        if (existing.isPresent()) {
            return existing.get();
        }
        Object lock = sessionLocks.computeIfAbsent(sessionKey, ignored -> new Object());
        synchronized (lock) {
            try {
                existing = sessions.find(sessionKey);
                if (existing.isPresent()) {
                    return existing.get();
                }
                DockerSession launched = launch(sessionKey);
                sessions.save(launched);
                return launched;
            } finally {
                sessionLocks.remove(sessionKey);
            }
        }
    }

    @Override
    public String upstreamToken(DockerSession session) {
        CachedToken cached = tokens.get(session.sessionKey());
        if (cached != null && cached.expiresAt().isAfter(Instant.now().plusSeconds(60))) {
            return cached.value();
        }
        String token = mintToken(session.microvmId());
        tokens.put(session.sessionKey(), new CachedToken(
                token, Instant.now().plus(Duration.ofMinutes(TOKEN_MINUTES - 1))));
        return token;
    }

    @Override
    public void terminate(DockerSession session) {
        tokens.remove(session.sessionKey());
        if (session.microvmId() == null || session.microvmId().isBlank()) {
            return;
        }
        try {
            microvms.terminateMicrovm(TerminateMicrovmRequest.builder()
                    .microvmIdentifier(session.microvmId())
                    .build());
        } catch (ResourceNotFoundException ignored) {
            // Already gone.
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "Failed to terminate Docker MicroVM " + session.microvmId(), e);
        }
    }

    @Override
    public void close() {
        tokens.clear();
        sessionLocks.clear();
    }

    private DockerSession launch(String sessionKey) {
        long now = Instant.now().getEpochSecond();
        long expiresAt = now + config.maxSessionSeconds();
        RunMicrovmRequest.Builder request = RunMicrovmRequest.builder()
                .imageIdentifier(config.imageArn())
                .imageVersion(config.imageVersion())
                .executionRoleArn(config.executionRoleArn())
                .ingressNetworkConnectors(List.of(config.httpIngressConnectorArn()))
                // The entrypoint starts dockerd before the hook server. The hook acknowledges
                // immediately; an empty payload is intentional because this VM is a remote Docker
                // daemon, not a CodeBuild job runner.
                .runHookPayload("{}")
                .idlePolicy(IdlePolicy.builder()
                        .maxIdleDurationSeconds(config.maxSessionSeconds())
                        .suspendedDurationSeconds(0)
                        .autoResumeEnabled(false)
                        .build())
                .maximumDurationInSeconds(config.maxSessionSeconds())
                .clientToken(UUID.nameUUIDFromBytes(
                        sessionKey.getBytes(StandardCharsets.UTF_8)).toString());
        if (!config.vpcEgressConnectorArn().isBlank()) {
            request.egressNetworkConnectors(List.of(config.vpcEgressConnectorArn()));
        }
        if (!config.logGroupName().isBlank()) {
            request.logging(Logging.builder()
                    .cloudWatch(CloudWatchLogging.builder()
                            .logGroup(config.logGroupName())
                            .logStream("docker-" + sessionKey.substring(0,
                                    Math.min(16, sessionKey.length())))
                            .build())
                    .build());
        }

        RunMicrovmResponse response;
        try {
            response = microvms.runMicrovm(request.build());
        } catch (RuntimeException e) {
            throw new IllegalStateException("RunMicrovm failed for Docker session", e);
        }
        String microvmId = response.microvmId();
        String endpoint = response.endpoint();
        if (microvmId == null || microvmId.isBlank()) {
            throw new IllegalStateException("RunMicrovm returned no microvmId");
        }
        DockerSession session = new DockerSession(sessionKey, microvmId, endpoint,
                now + config.idleSessionSeconds(), expiresAt);
        try {
            return waitForReady(session);
        } catch (RuntimeException e) {
            terminate(session);
            throw e;
        }
    }

    private DockerSession waitForReady(DockerSession session) {
        Instant deadline = Instant.now().plus(READY_TIMEOUT);
        String lastState = "UNKNOWN";
        while (Instant.now().isBefore(deadline)) {
            String endpoint = session.endpoint();
            if (endpoint == null || endpoint.isBlank()) {
                GetMicrovmResponse current = microvms.getMicrovm(GetMicrovmRequest.builder()
                        .microvmIdentifier(session.microvmId()).build());
                endpoint = current.endpoint();
                MicrovmState state = current.state();
                lastState = state == null ? "UNKNOWN" : state.toString();
                if (state == MicrovmState.TERMINATED || state == MicrovmState.SUSPENDED) {
                    throw new IllegalStateException("Docker MicroVM entered " + lastState + ": "
                            + current.stateReason());
                }
                if (endpoint == null || endpoint.isBlank()) {
                    sleep();
                    continue;
                }
                session = new DockerSession(session.sessionKey(), session.microvmId(), endpoint,
                        session.idleExpiresAt(), session.expiresAt());
            }
            try {
                String token = mintToken(session.microvmId());
                tokens.put(session.sessionKey(), new CachedToken(
                        token, Instant.now().plus(Duration.ofMinutes(TOKEN_MINUTES - 1))));
                if (ping(endpoint, token)) {
                    sessions.save(session);
                    return session;
                }
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "Docker MicroVM not ready yet", e);
            }
            sleep();
        }
        throw new IllegalStateException("Docker MicroVM did not become ready within "
                + READY_TIMEOUT.toSeconds() + "s (last state " + lastState + ")");
    }

    private String mintToken(String microvmId) {
        CreateMicrovmAuthTokenResponse response = microvms.createMicrovmAuthToken(
                CreateMicrovmAuthTokenRequest.builder()
                        .microvmIdentifier(microvmId)
                        .expirationInMinutes(TOKEN_MINUTES)
                        .allowedPorts(PortSpecification.builder().port(DOCKER_PORT).build())
                        .build());
        Map<String, String> token = response.authToken();
        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("CreateMicrovmAuthToken returned no token");
        }
        String value = token.get("X-aws-proxy-auth");
        if (value == null) {
            value = token.values().iterator().next();
        }
        return value;
    }

    private boolean ping(String endpoint, String token) {
        URI uri = URI.create(normalizeEndpoint(endpoint) + "/_ping");
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("X-aws-proxy-auth", token)
                .header("X-aws-proxy-port", Integer.toString(DOCKER_PORT))
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException | java.io.IOException e) {
            return false;
        }
    }

    private static String normalizeEndpoint(String endpoint) {
        String value = endpoint.trim();
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://" + value;
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static void sleep() {
        try {
            Thread.sleep(1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for Docker MicroVM", e);
        }
    }

    private record CachedToken(String value, Instant expiresAt) {
    }
}