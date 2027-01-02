// Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease;
import java.util.Optional;

/**
 * Durable storage contract for the framework-neutral Docker lease runtime.
 *
 * <p>The contract intentionally contains only lifecycle state. Implementations may maintain
 * additional records for product-specific quotas, audit trails, or metering, but those concerns
 * are not part of this community API.</p>
 */
public interface DockerLeaseStore {
    Optional<DockerLease> get(String leaseId);

    /**
     * Creates a lease exactly once.
     *
     * @return {@code true} when created, or {@code false} when a lease with the same ID already exists
     */
    boolean create(DockerLease lease);

    /**
     * Replaces a lease only when its persisted state and version equal {@code expected}.
     *
     * @throws ConcurrentDockerLeaseTransitionException when the expected state is stale
     */
    void replace(DockerLease expected, DockerLease updated);
}
