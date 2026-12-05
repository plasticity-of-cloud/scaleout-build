/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import java.io.IOException;

/** Parses CodeBuild project and runner JSON documents. */
public interface ProjectParser {

    CodeBuildProject parseProject(String json) throws IOException;

    RunnerConfig parseRunnerConfig(String json) throws IOException;

    ValidationResult validateProject(CodeBuildProject project, RunnerConfig runnerConfig);
}
