/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.controlplane.api.client;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Caches a session's short-lived MicroVM ingress token and refreshes it before expiry.
 *
 * <p>The Docker CLI does not know about the MicroVM token at all. The local proxy calls this
 * supplier for each new upstream connection; a long-lived BuildKit hijack keeps the connection it
 * already established.
 */
public final class DockerSessionTokenSupplier implements Supplier<String> {

    private final DockerSessionClient sessions;
    private final String sessionId;
    private final Duration refreshBefore;
    private volatile DockerSessionClient.Session session;
    private volatile Instant tokenExpiresAt = Instant.EPOCH;

    public DockerSessionTokenSupplier(DockerSessionClient sessions, String sessionId,
                                      DockerSessionClient.Session initial) {
        this(sessions, sessionId, initial, Duration.ofMinutes(5));
    }

    public DockerSessionTokenSupplier(DockerSessionClient sessions, String sessionId,
                                      DockerSessionClient.Session initial,
                                      Duration refreshBefore) {
        if (sessions == null) {
            throw new IllegalArgumentException("sessions");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId");
        }
        this.sessions = sessions;
        this.sessionId = sessionId;
        this.refreshBefore = refreshBefore == null ? Duration.ofMinutes(5) : refreshBefore;
        this.session = initial;
        if (initial != null && initial.authToken() != null && !initial.authToken().isBlank()) {
            this.tokenExpiresAt = Instant.now().plus(Duration.ofMinutes(55));
        }
    }

    @Override
    public String get() {
        DockerSessionClient.Session current = session;
        if (current != null && current.authToken() != null && !current.authToken().isBlank()
                && Instant.now().isBefore(tokenExpiresAt.minus(refreshBefore))) {
            return current.authToken();
        }
        synchronized (this) {
            current = session;
            if (current != null && current.authToken() != null && !current.authToken().isBlank()
                    && Instant.now().isBefore(tokenExpiresAt.minus(refreshBefore))) {
                return current.authToken();
            }
            current = sessions.refresh(sessionId);
            if (current.authToken() == null || current.authToken().isBlank()) {
                throw new IllegalStateException("Docker session returned no auth token");
            }
            session = current;
            tokenExpiresAt = Instant.now().plus(Duration.ofMinutes(55));
            return current.authToken();
        }
    }

    public String sessionId() {
        return sessionId;
    }
}