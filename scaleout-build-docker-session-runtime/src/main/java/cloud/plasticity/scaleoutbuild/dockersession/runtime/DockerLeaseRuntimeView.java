/*
 * Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import java.time.Instant;

/** Runtime operation result. An ingress token is present only after explicit token issuance. */
public record DockerLeaseRuntimeView(String leaseId, String endpoint, String state, Instant expiresAt,
                                     String authToken) {
    public DockerLeaseRuntimeView withoutToken() {
        return new DockerLeaseRuntimeView(leaseId, endpoint, state, expiresAt, null);
    }
}
