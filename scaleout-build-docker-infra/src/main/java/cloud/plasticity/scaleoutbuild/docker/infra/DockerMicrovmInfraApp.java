/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.docker.infra;

import software.amazon.awscdk.App;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.StackProps;

/** CDK entry point for the standalone Docker MicroVM session stack. */
public final class DockerMicrovmInfraApp {
    private DockerMicrovmInfraApp() {
    }

    public static void main(String[] args) {
        App app = new App();
        String account = (String) app.getNode().tryGetContext("account");
        String region = (String) app.getNode().tryGetContext("region");
        StackProps.Builder properties = StackProps.builder()
                .description("scaleout-build IAM-invoked Docker sessions on Lambda MicroVMs");
        if (account != null && region != null) {
            properties.env(Environment.builder().account(account).region(region).build());
        }
        new DockerMicrovmInfraStack(app, "ScaleoutBuildDockerMicroVm", properties.build());
        app.synth();
    }
}
