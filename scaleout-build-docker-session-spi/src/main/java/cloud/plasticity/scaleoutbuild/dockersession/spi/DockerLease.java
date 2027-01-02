/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

import java.time.Instant;
import java.util.Objects;

/** Immutable lease view returned by a Docker control plane. Ingress tokens are deliberately absent. */
public record DockerLease(String leaseId, String leaseName, DockerLeaseSubject subject,
                          String organizationId, String microvmId, String endpoint,
                          DockerLeaseState state, Instant createdAt, Instant expiresAt,
                          Instant suspendedUntil, long version) {
    public DockerLease {
        require(leaseId, "leaseId");
        require(leaseName, "leaseName");
        Objects.requireNonNull(subject, "subject");
        require(organizationId, "organizationId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative");
        }
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
