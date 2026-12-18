/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

/** The runner-owned S3 key layout. Callers do not choose these prefixes. */
final class RunnerPaths {

    private RunnerPaths() {
    }

    static String planKey(String runId) {
        return planKey("runs", runId);
    }

    static String planKey(String storagePrefix, String runId) {
        return prefix(storagePrefix) + "/" + safeSegment(runId) + "/plan.json";
    }

    static String statusKey(String runId, String jobId) {
        return statusKey("runs", runId, jobId);
    }

    static String statusKey(String storagePrefix, String runId, String jobId) {
        return prefix(storagePrefix) + "/" + safeSegment(runId) + "/status/"
                + safeSegment(jobId) + ".json";
    }

    static String artifactPrefix(String runId) {
        return artifactPrefix("runs", runId);
    }

    static String artifactPrefix(String storagePrefix, String runId) {
        return prefix(storagePrefix) + "/" + safeSegment(runId) + "/artifacts";
    }

    static String reportPrefix(String runId) {
        return reportPrefix("runs", runId);
    }

    static String reportPrefix(String storagePrefix, String runId) {
        return prefix(storagePrefix) + "/" + safeSegment(runId) + "/reports";
    }

    /** Derives the status key from a plan key without assuming the default prefix. */
    static String statusKeyFromPlanKey(String planKey, String runId, String jobId) {
        String prefix = null;
        if (planKey != null) {
            int marker = planKey.lastIndexOf("/plan.json");
            if (marker > 0) {
                prefix = planKey.substring(0, marker);
            }
        }
        if (prefix == null) {
            return statusKey(runId, jobId);
        }
        return prefix + "/status/" + safeSegment(jobId) + ".json";
    }

    private static String prefix(String value) {
        String prefix = value == null || value.isBlank() ? "runs" : value;
        while (prefix.startsWith("/")) {
            prefix = prefix.substring(1);
        }
        while (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix.isEmpty() ? "runs" : prefix;
    }

    /** Mirrors the worker's S3Keys.safeSegment so both sides address the same status object. */
    private static String safeSegment(String value) {
        if (value == null || value.isBlank()) {
            return "_";
        }
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            safe.append(Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-'
                    ? c : '_');
        }
        String result = safe.toString();
        return result.equals(".") || result.equals("..") || result.isEmpty() ? "_" : result;
    }
}