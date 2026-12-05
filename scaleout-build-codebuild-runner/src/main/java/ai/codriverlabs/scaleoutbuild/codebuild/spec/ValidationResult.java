/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import java.util.List;

/** Validation result with a stable JSON shape for the CLI. */
public record ValidationResult(List<ValidationDiagnostic> diagnostics) {

    public ValidationResult {
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }

    public boolean valid() {
        return !ValidationDiagnostic.hasErrors(diagnostics);
    }
}
