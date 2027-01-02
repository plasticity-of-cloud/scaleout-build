/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.resource;

import java.time.Instant;

/** Typed HTTP response. authToken exists only on an explicit token response and is never persisted. */
public record DockerLeaseResponse(String leaseId, String endpoint, String state, Instant expiresAt,
                                  String authToken) {
    public DockerLeaseResponse withoutToken() {
        return new DockerLeaseResponse(leaseId, endpoint, state, expiresAt, null);
    }
}
