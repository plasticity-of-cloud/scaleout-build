/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import java.util.List;

/** JUnit report selection. */
public record ReportPlan(
        String group,
        List<String> files,
        String baseDirectory,
        boolean discardPaths) {

    public ReportPlan {
        files = files == null ? List.of() : List.copyOf(files);
    }
}
