/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/** The supported subset of an object returned by codebuild:BatchGetProjects. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CodeBuildProject(
        String name,
        Source source,
        Artifacts artifacts,
        Environment environment,
        String serviceRole,
        Integer timeoutInMinutes,
        LogsConfig logsConfig,
        Object vpcConfig,
        Object cache,
        Object secondaryArtifacts,
        Object secondarySources,
        Object buildBatchConfig,
        String sourceVersion,
        Object webhook,
        Object secondarySourceVersions,
        Object fileSystemLocations,
        Object dockerServer,
        Object encryptionKey,
        Integer queuedTimeoutInMinutes) {

    /** Constructor for the original reduced shape, kept for callers that build the model. */
    public CodeBuildProject(
            String name,
            Source source,
            Artifacts artifacts,
            Environment environment,
            String serviceRole,
            Integer timeoutInMinutes,
            LogsConfig logsConfig,
            Object vpcConfig,
            Object cache,
            Object secondaryArtifacts,
            Object secondarySources,
            Object buildBatchConfig) {
        this(name, source, artifacts, environment, serviceRole, timeoutInMinutes, logsConfig,
                vpcConfig, cache, secondaryArtifacts, secondarySources, buildBatchConfig,
                null, null, null, null, null, null, null);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Source(
            String type,
            String location,
            String buildspec,
            String buildspecOverride,
            Object gitSubmodulesConfig) {

        public Source(String type, String location, String buildspec, String buildspecOverride) {
            this(type, location, buildspec, buildspecOverride, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Artifacts(String type, String location, String path, String name,
                            String namespaceType, String packaging, Object overrideArtifactName) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Environment(
            String type,
            String image,
            String computeType,
            Boolean privilegedMode,
            List<EnvironmentVariable> environmentVariables,
            Object registryCredential,
            String imagePullCredentialsType,
            Object certificate) {
        public Environment {
            environmentVariables = environmentVariables == null ? List.of()
                    : List.copyOf(environmentVariables);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EnvironmentVariable(String name, String value, String type) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LogsConfig(CloudWatchLogs cloudWatchLogs, Object s3Logs) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CloudWatchLogs(String groupName, String streamName, String status) {
    }
}
