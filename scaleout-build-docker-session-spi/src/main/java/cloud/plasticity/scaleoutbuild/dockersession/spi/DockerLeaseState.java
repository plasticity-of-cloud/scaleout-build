/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

/** Lifecycle states that consume a lease quota until terminal. */
public enum DockerLeaseState {
    CREATING,
    RUNNING,
    SUSPENDING,
    SUSPENDED,
    RESUMING,
    TERMINATING,
    TERMINATED,
    FAILED;

    /** Running, transitional, and suspended leases all count against policy quotas. */
    public boolean isLive() {
        return switch (this) {
            case CREATING, RUNNING, SUSPENDING, SUSPENDED, RESUMING, TERMINATING -> true;
            case TERMINATED, FAILED -> false;
        };
    }
}
