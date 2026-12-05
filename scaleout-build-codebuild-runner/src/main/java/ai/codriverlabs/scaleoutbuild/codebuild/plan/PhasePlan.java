/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import java.util.List;

/** Immutable commands for one buildspec phase. */
public record PhasePlan(
        String name,
        List<String> commands,
        List<String> finallyCommands,
        String onFailure) {

    public PhasePlan {
        commands = commands == null ? List.of() : List.copyOf(commands);
        finallyCommands = finallyCommands == null ? List.of() : List.copyOf(finallyCommands);
        onFailure = onFailure == null || onFailure.isBlank() ? "ABORT" : onFailure;
    }
}
