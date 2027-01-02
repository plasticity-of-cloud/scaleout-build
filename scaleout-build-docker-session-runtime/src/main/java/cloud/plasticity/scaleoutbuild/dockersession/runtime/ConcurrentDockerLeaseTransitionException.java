// Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

/** Raised when a durable lease lifecycle transition loses its optimistic-concurrency race. */
public final class ConcurrentDockerLeaseTransitionException extends RuntimeException {
    public ConcurrentDockerLeaseTransitionException(String leaseId) {
        super("Docker lease state changed concurrently: " + leaseId);
    }
}
