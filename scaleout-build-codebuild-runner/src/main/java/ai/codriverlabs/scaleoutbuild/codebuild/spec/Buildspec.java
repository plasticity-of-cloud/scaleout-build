/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/** Strict representation of the supported buildspec 0.2 subset. */
@JsonIgnoreProperties(ignoreUnknown = false)
public record Buildspec(
        String version,
        @JsonProperty("run-as") String runAs,
        Env env,
        Map<String, Phase> phases,
        Map<String, Report> reports,
        Artifacts artifacts,
        Cache cache,
        Batch batch,
        Proxy proxy) {

    public Buildspec {
        phases = phases == null ? Map.of() : Map.copyOf(phases);
        reports = reports == null ? Map.of() : Map.copyOf(reports);
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Env(
            String shell,
            Map<String, String> variables,
            @JsonProperty("parameter-store") Map<String, String> parameterStore,
            @JsonProperty("secrets-manager") Map<String, String> secretsManager,
            @JsonProperty("exported-variables") List<String> exportedVariables,
            @JsonProperty("git-credential-helper") String gitCredentialHelper) {
        public Env {
            variables = variables == null ? Map.of() : Map.copyOf(variables);
            parameterStore = parameterStore == null ? Map.of() : Map.copyOf(parameterStore);
            secretsManager = secretsManager == null ? Map.of() : Map.copyOf(secretsManager);
            exportedVariables = exportedVariables == null ? List.of() : List.copyOf(exportedVariables);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Phase(
            @JsonProperty("run-as") String runAs,
            @JsonProperty("on-failure") String onFailure,
            @JsonProperty("runtime-versions") Map<String, String> runtimeVersions,
            List<String> commands,
            @JsonProperty("finally") List<String> finallyCommands) {
        public Phase {
            runtimeVersions = runtimeVersions == null ? Map.of() : Map.copyOf(runtimeVersions);
            commands = commands == null ? List.of() : List.copyOf(commands);
            finallyCommands = finallyCommands == null ? List.of() : List.copyOf(finallyCommands);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Artifacts(
            List<String> files,
            String name,
            @JsonProperty("discard-paths") Boolean discardPaths,
            @JsonProperty("base-directory") String baseDirectory,
            @JsonProperty("exclude-paths") List<String> excludePaths,
            @JsonProperty("enable-symlinks") Boolean enableSymlinks,
            @JsonProperty("s3-prefix") String s3Prefix,
            @JsonProperty("secondary-artifacts") Map<String, SecondaryArtifact> secondaryArtifacts) {
        public Artifacts {
            files = files == null ? List.of() : List.copyOf(files);
            excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
            secondaryArtifacts = secondaryArtifacts == null ? Map.of() : Map.copyOf(secondaryArtifacts);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record SecondaryArtifact(
            List<String> files,
            String name,
            @JsonProperty("discard-paths") Boolean discardPaths,
            @JsonProperty("base-directory") String baseDirectory,
            @JsonProperty("exclude-paths") List<String> excludePaths) {
        public SecondaryArtifact {
            files = files == null ? List.of() : List.copyOf(files);
            excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Report(
            List<String> files,
            @JsonProperty("base-directory") String baseDirectory,
            @JsonProperty("discard-paths") Boolean discardPaths,
            @JsonProperty("file-format") String fileFormat) {
        public Report {
            files = files == null ? List.of() : List.copyOf(files);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Cache(String type, List<String> paths, String mode) {
        public Cache {
            paths = paths == null ? List.of() : List.copyOf(paths);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Batch(
            @JsonProperty("fast-fail") Boolean fastFail,
            @JsonProperty("build-list") List<Object> buildList,
            @JsonProperty("build-matrix") Object buildMatrix,
            @JsonProperty("build-graph") List<Object> buildGraph,
            @JsonProperty("build-fanout") Object buildFanout) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record Proxy(
            @JsonProperty("upload-artifacts") String uploadArtifacts,
            String logs) {
    }
}
