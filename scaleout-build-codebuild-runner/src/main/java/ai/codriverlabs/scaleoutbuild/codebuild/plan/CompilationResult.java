/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationResult;

/** Result of compiling a buildspec/project into an executable plan. */
public record CompilationResult(ExecutionPlan plan, ValidationResult validation) {

    public boolean valid() {
        return validation.valid();
    }
}
