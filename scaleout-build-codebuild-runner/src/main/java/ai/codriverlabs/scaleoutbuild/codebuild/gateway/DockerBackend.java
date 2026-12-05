/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import ai.codriverlabs.scaleoutbuild.codebuild.gateway.DockerSessionStore.DockerSession;

/** Supplies the private Docker daemon used by one gateway session. */
public interface DockerBackend extends AutoCloseable {

    DockerSession ensureSession(String sessionKey);

    /** A short-lived credential for the private upstream, or empty when no auth is required. */
    String upstreamToken(DockerSession session);

    void terminate(DockerSession session);

    @Override
    void close();
}