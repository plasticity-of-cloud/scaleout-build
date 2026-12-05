/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import ai.codriverlabs.scaleoutbuild.codebuild.gateway.DockerSessionStore.DockerSession;

/**
 * Loopback/upstream backend used to smoke-test the gateway without AWS credentials. A deployment
 * must never use this: it deliberately has no per-session isolation.
 */
public final class StaticDockerBackend implements DockerBackend {

    private final String endpoint;
    private final long maxSessionSeconds;
    private final long idleSessionSeconds;

    public StaticDockerBackend(String endpoint, long maxSessionSeconds, long idleSessionSeconds) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("endpoint");
        }
        this.endpoint = endpoint;
        this.maxSessionSeconds = maxSessionSeconds;
        this.idleSessionSeconds = idleSessionSeconds;
    }

    @Override
    public DockerSession ensureSession(String sessionKey) {
        long now = System.currentTimeMillis() / 1000L;
        return new DockerSession(sessionKey, "local", endpoint,
                now + idleSessionSeconds, now + maxSessionSeconds);
    }

    @Override
    public String upstreamToken(DockerSession session) {
        return "";
    }

    @Override
    public void terminate(DockerSession session) {
        // Nothing to terminate for an externally managed local daemon.
    }

    @Override
    public void close() {
        // Nothing to close.
    }
}