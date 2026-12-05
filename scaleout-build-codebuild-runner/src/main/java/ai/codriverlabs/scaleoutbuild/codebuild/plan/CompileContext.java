/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

/** Run-specific values supplied after offline validation. */
public record CompileContext(
        String runId,
        String sourceBucket,
        String sourceKey,
        String sourceSha256,
        String artifactBucket,
        String artifactPrefix,
        String logGroupName) {

    public CompileContext {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        if (sourceBucket == null || sourceBucket.isBlank()) {
            throw new IllegalArgumentException("sourceBucket is required");
        }
        if (sourceKey == null || sourceKey.isBlank()) {
            throw new IllegalArgumentException("sourceKey is required");
        }
        if (sourceSha256 == null || sourceSha256.isBlank()) {
            throw new IllegalArgumentException("sourceSha256 is required");
        }
    }
}
