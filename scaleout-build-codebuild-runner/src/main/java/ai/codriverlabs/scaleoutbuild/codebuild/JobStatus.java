/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild;

import java.util.List;

/** Worker-authored terminal result. */
public record JobStatus(
        String runId,
        String jobId,
        String status,
        int exitCode,
        String startedAt,
        String finishedAt,
        List<PhaseResult> phases,
        List<String> artifacts,
        List<String> reports,
        String failureReason,
        String imageDigest) {

    public JobStatus {
        phases = phases == null ? List.of() : List.copyOf(phases);
        artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        reports = reports == null ? List.of() : List.copyOf(reports);
    }
}
