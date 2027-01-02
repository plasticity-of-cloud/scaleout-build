/*
 * Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import java.util.Optional;

/** Deployment-owned settings, never accepted from a lease request. */
public record DockerLeaseRuntimeSettings(String sessionsTable, String imageArn, String imageVersion,
                                         String executionRoleArn, String httpIngressArn,
                                         Optional<String> vpcEgressConnectorArn,
                                         Optional<String> logGroupName) {
    public DockerLeaseRuntimeSettings {
        require(sessionsTable, "sessionsTable");
        require(imageArn, "imageArn");
        require(imageVersion, "imageVersion");
        require(executionRoleArn, "executionRoleArn");
        require(httpIngressArn, "httpIngressArn");
        vpcEgressConnectorArn = vpcEgressConnectorArn == null ? Optional.empty() : vpcEgressConnectorArn;
        logGroupName = logGroupName == null ? Optional.empty() : logGroupName;
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
    }
}
