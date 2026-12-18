/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import ai.codriverlabs.scaleoutbuild.codebuild.plan.CompilationResult;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.CompileContext;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.PlanCompilerImpl;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

/** {@code scaleout-codebuild validate} — offline compatibility check. */
@Command(
        name = "validate",
        description = "Validate a buildspec, CodeBuild project and runner configuration without "
                + "making AWS calls",
        mixinStandardHelpOptions = true)
public final class ValidateCommand implements Callable<Integer> {

    @ParentCommand
    RunnerCli parent;

    @Option(names = "--project", required = true, description = "CodeBuild project JSON")
    Path project;

    @Option(names = "--buildspec", required = true, description = "buildspec YAML or JSON")
    Path buildspec;

    @Option(names = "--runner-config", required = true, description = "runner JSON")
    Path runnerConfig;

    @Override
    public Integer call() {
        CliSupport.Inputs inputs = CliSupport.loadInputs(project, buildspec, runnerConfig);
        if (!inputs.validation().valid()) {
            CliSupport.printValidation(inputs.validation(), parent.rawJson);
            return CliSupport.EXIT_VALIDATION;
        }

        // Validation includes the compiler's policy checks (for example secret allowlists),
        // not just YAML/JSON parsing. No AWS calls are made.
        String bucket = inputs.runnerConfig() != null
                && inputs.runnerConfig().artifacts() != null
                && inputs.runnerConfig().artifacts().bucket() != null
                ? inputs.runnerConfig().artifacts().bucket() : "validate";
        String prefix = inputs.runnerConfig() != null
                && inputs.runnerConfig().artifacts() != null
                ? inputs.runnerConfig().artifacts().prefix() : "runs";
        CompileContext context = new CompileContext(
                "validate", bucket, "validate/source.zip", "0".repeat(64),
                bucket, prefix, null);
        CompilationResult compiled = new PlanCompilerImpl().compile(
                inputs.project(), inputs.buildspec(), inputs.runnerConfig(), context);
        CliSupport.printValidation(compiled.validation(), parent.rawJson);
        return compiled.valid() ? CliSupport.EXIT_SUCCESS : CliSupport.EXIT_VALIDATION;
    }
}