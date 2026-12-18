/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/** Runner-owned configuration; callers may not supply these values at run time. */
@JsonIgnoreProperties(ignoreUnknown = false)
public record RunnerConfig(
        String backend,
        Fargate fargate,
        MicroVm microvm,
        Artifacts artifacts,
        Logs logs,
        GitHub github,
        Docker docker,
        Security security,
        List<String> sourceExcludes) {

    public RunnerConfig {
        backend = backend == null ? "auto" : backend;
        sourceExcludes = sourceExcludes == null ? List.of() : List.copyOf(sourceExcludes);
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Fargate(
            String clusterArn,
            List<String> subnetIds,
            List<String> securityGroupIds,
            String taskExecutionRoleArn,
            String taskRoleArn,
            String image,
            String logGroupName,
            Integer cpu,
            Integer memoryMiB,
            String architecture) {
        public Fargate {
            subnetIds = subnetIds == null ? List.of() : List.copyOf(subnetIds);
            securityGroupIds = securityGroupIds == null ? List.of() : List.copyOf(securityGroupIds);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record MicroVm(
            String imageArn,
            String imageVersion,
            String executionRoleArn,
            String vpcEgressConnectorArn,
            String logGroupName) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Artifacts(String bucket, String prefix) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Logs(String groupName) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record GitHub(String checkName, String tokenEnvironmentVariable, String repository) {
    }

    /** Optional Docker target metadata used to report the pushed image digest. */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Docker(String repository, String imageTag) {
    }

    /**
     * Deployment-owned allowlist for secret references. The runner config is operator-supplied,
     * so an untrusted buildspec cannot widen it. Empty lists mean secret resolution is disabled.
     */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Security(
            List<String> allowedSecretArns,
            List<String> allowedSsmParameterArns) {
        public Security {
            allowedSecretArns = allowedSecretArns == null ? List.of()
                    : List.copyOf(allowedSecretArns);
            allowedSsmParameterArns = allowedSsmParameterArns == null ? List.of()
                    : List.copyOf(allowedSsmParameterArns);
        }
    }
}
