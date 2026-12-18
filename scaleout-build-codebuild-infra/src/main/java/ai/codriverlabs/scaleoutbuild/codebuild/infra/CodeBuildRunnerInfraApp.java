/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.infra;

import software.amazon.awscdk.App;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.StackProps;

/**
 * CDK entry point for the CodeBuild-compatible runner.
 *
 * <p>This is deliberately a separate app/stack from the native-build control plane. The two
 * products share no data-plane resources; see docs/design/codebuild-compatible-runner.md section 5.
 *
 * <p>Account and region are resolved from the caller's AWS credentials at deploy time unless both
 * are supplied as context, matching {@code ControlPlaneInfraApp}: leaving them unset keeps the
 * synthesized asset destinations portable across accounts and regions.
 */
public final class CodeBuildRunnerInfraApp {

    private CodeBuildRunnerInfraApp() {
    }

    public static void main(String[] args) {
        App app = new App();

        String account = (String) app.getNode().tryGetContext("account");
        String region = (String) app.getNode().tryGetContext("region");

        StackProps.Builder propsBuilder = StackProps.builder()
                .description("CodeBuild-compatible runner: Fargate/MicroVM data plane, runner "
                        + "Lambda, reaper and Step Functions orchestration");

        if (account != null && region != null) {
            propsBuilder.env(Environment.builder()
                    .account(account)
                    .region(region)
                    .build());
        }

        new CodeBuildRunnerStack(app, "ScaleoutBuildCodeBuildRunner", propsBuilder.build());
        app.synth();
    }
}