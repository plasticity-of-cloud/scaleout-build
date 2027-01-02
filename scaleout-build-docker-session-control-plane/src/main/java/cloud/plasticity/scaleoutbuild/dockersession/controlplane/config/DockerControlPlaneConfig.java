/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.util.Optional;

@ConfigMapping(prefix = "scaleout.docker")
public interface DockerControlPlaneConfig {
    String sessionsTable();
    String imageArn();
    String imageVersion();
    String executionRoleArn();
    String httpIngressArn();
    Optional<String> vpcEgressConnectorArn();
    Optional<String> logGroupName();

    @WithDefault("60") int idleSuspendSeconds();
    @WithDefault("60") int suspendedRetentionSeconds();
    @WithDefault("28800") int maximumLifetimeSeconds();

    Auth auth();
    interface Auth {
        @WithDefault("false") boolean allowDevPrincipal();
        Optional<String> devPrincipalArn();
    }
}
