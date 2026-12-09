/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import java.util.List;

/** Stable, machine-readable validation finding. */
public record ValidationDiagnostic(
        Severity severity,
        String code,
        String path,
        String message) {

    public enum Severity {
        ERROR,
        WARNING
    }

    public static ValidationDiagnostic error(String code, String path, String message) {
        return new ValidationDiagnostic(Severity.ERROR, code, path, message);
    }

    public static ValidationDiagnostic warning(String code, String path, String message) {
        return new ValidationDiagnostic(Severity.WARNING, code, path, message);
    }

    public static boolean hasErrors(List<ValidationDiagnostic> diagnostics) {
        return diagnostics.stream().anyMatch(d -> d.severity() == Severity.ERROR);
    }
}
