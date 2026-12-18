/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import java.util.List;

/** Artifact selection for one primary or secondary artifact. */
public record ArtifactPlan(
        String identifier,
        List<String> files,
        String baseDirectory,
        boolean discardPaths,
        List<String> excludePaths) {

    public ArtifactPlan {
        files = files == null ? List.of() : List.copyOf(files);
        excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
    }
}
