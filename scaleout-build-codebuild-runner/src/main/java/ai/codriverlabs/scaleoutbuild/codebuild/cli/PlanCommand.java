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

/** {@code scaleout-codebuild plan} — deterministic offline compilation. */
@Command(
        name = "plan",
        description = "Compile a buildspec/project into a deterministic execution plan",
        mixinStandardHelpOptions = true)
public final class PlanCommand implements Callable<Integer> {

    @ParentCommand
    RunnerCli parent;

    @Option(names = "--project", required = true, description = "CodeBuild project JSON")
    Path project;

    @Option(names = "--buildspec", required = true, description = "buildspec YAML or JSON")
    Path buildspec;

    @Option(names = "--runner-config", required = true, description = "runner JSON")
    Path runnerConfig;

    @Option(
            names = "--output",
            description = "Write the plan JSON to this file instead of stdout")
    Path output;

    @Override
    public Integer call() {
        CliSupport.Inputs inputs = CliSupport.loadInputs(project, buildspec, runnerConfig);
        if (!inputs.validation().valid()) {
            CliSupport.printValidation(inputs.validation(), parent.rawJson);
            return CliSupport.EXIT_VALIDATION;
        }

        CompileContext context = CliSupport.offlineContext(inputs.runnerConfig());
        CompilationResult result = new PlanCompilerImpl().compile(
                inputs.project(), inputs.buildspec(), inputs.runnerConfig(), context);
        if (!result.valid()) {
            CliSupport.printValidation(result.validation(), parent.rawJson);
            return CliSupport.EXIT_VALIDATION;
        }

        String json = CliSupport.toJson(result.plan(), parent.rawJson);
        if (output == null) {
            System.out.println(json);
        } else {
            CliSupport.writeOutput(output, json + System.lineSeparator());
        }
        return CliSupport.EXIT_SUCCESS;
    }
}