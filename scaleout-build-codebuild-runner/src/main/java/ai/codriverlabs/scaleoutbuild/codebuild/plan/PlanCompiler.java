/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import ai.codriverlabs.scaleoutbuild.codebuild.spec.Buildspec;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.CodeBuildProject;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.RunnerConfig;

/** Compiles the supported CodeBuild subset into an immutable execution plan. */
public interface PlanCompiler {

    CompilationResult compile(CodeBuildProject project, Buildspec buildspec,
                              RunnerConfig runnerConfig, CompileContext context);
}
