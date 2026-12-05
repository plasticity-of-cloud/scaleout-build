/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild;

import java.util.Map;

/** Mutable control-plane state for one job. */
public record JobRecord(
        String runId,
        String jobId,
        String projectName,
        String backend,
        String state,
        String planBucket,
        String planKey,
        String backendHandle,
        String logGroupName,
        String logStreamName,
        String artifactPrefix,
        String reportPrefix,
        String failureReason,
        String createdAt,
        String updatedAt,
        String lastHeartbeatAt,
        String expiresAt,
        Map<String, String> phaseStates) {

    public JobRecord {
        phaseStates = phaseStates == null ? Map.of() : Map.copyOf(phaseStates);
    }
}
