/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild;

/** Per-phase result written by the worker. */
public record PhaseResult(
        String name,
        String status,
        int exitCode,
        long durationMillis) {
}
