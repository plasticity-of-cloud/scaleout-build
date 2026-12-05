/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Immutable, secret-free input to the worker. */
public record ExecutionPlan(
        int schemaVersion,
        String runId,
        String jobId,
        String projectName,
        Backend backend,
        int timeoutMinutes,
        Source source,
        Workspace workspace,
        Environment environment,
        List<PhasePlan> phases,
        ArtifactPlan artifacts,
        List<ArtifactPlan> secondaryArtifacts,
        List<ReportPlan> reports,
        Docker docker,
        String image,
        int cpu,
        int memoryMiB,
        String architecture,
        String logGroupName,
        String storagePrefix) {

    public ExecutionPlan {
        schemaVersion = schemaVersion == 0 ? 1 : schemaVersion;
        jobId = jobId == null ? "main" : jobId;
        phases = phases == null ? List.of() : List.copyOf(phases);
        secondaryArtifacts = secondaryArtifacts == null ? List.of()
                : List.copyOf(secondaryArtifacts);
        reports = reports == null ? List.of() : List.copyOf(reports);
        storagePrefix = normalizePrefix(storagePrefix);
        architecture = architecture == null || architecture.isBlank()
                ? "x86_64" : architecture;
    }

    /** The run-scoped prefix beneath which all mutable objects live. */
    public String runPrefix() {
        return storagePrefix + "/" + runId;
    }

    public String artifactPrefix() {
        return runPrefix() + "/artifacts";
    }

    public String reportPrefix() {
        return runPrefix() + "/reports";
    }

    public String statusKey() {
        return runPrefix() + "/status/" + (jobId == null ? "main" : jobId) + ".json";
    }

    private static String normalizePrefix(String value) {
        String prefix = value == null || value.isBlank() ? "runs" : value.trim();
        while (prefix.startsWith("/")) {
            prefix = prefix.substring(1);
        }
        while (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix.isEmpty() ? "runs" : prefix;
    }

    public record Source(String bucket, String key, String sha256) {
    }

    public record Workspace(String bucket, String prefix) {
    }

    public record Environment(
            Map<String, String> variables,
            Map<String, String> parameterStore,
            Map<String, String> secretsManager) {
        public Environment {
            // Sorted, insertion-ordered copies keep the serialized plan byte-for-byte stable
            // across JVMs; Map.copyOf does not guarantee iteration order.
            variables = sortedCopy(variables);
            parameterStore = sortedCopy(parameterStore);
            secretsManager = sortedCopy(secretsManager);
        }

        private static Map<String, String> sortedCopy(Map<String, String> input) {
            if (input == null || input.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new TreeMap<>(input));
        }
    }

    public record Docker(boolean required, String repository, String imageTag) {
    }
}
