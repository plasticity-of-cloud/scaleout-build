/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.IExecutionExceptionHandler;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;

/**
 * Entry point for the CodeBuild-compatible runner.
 *
 * <pre>
 * scaleout-codebuild validate --project project.json --buildspec buildspec.yml --runner-config runner.json
 * scaleout-codebuild plan     --project project.json --buildspec buildspec.yml --runner-config runner.json --output plan.json
 * scaleout-codebuild run      --project project.json --buildspec buildspec.yml --runner-config runner.json \
 *                             --source ./src --state-machine-arn arn:aws:states:... --artifact-bucket my-runner-artifacts --wait
 * eval "$(scaleout-codebuild docker-env --gateway docker-build.example.com --token-secret-arn arn:...)"
 * docker build .
 * </pre>
 *
 * <p>Exit codes: 0 success, 1 internal/execution failure, 2 validation or command-line usage error.
 */
@Command(
        name = "scaleout-codebuild",
        description = "Validate, compile and run CodeBuild-compatible buildspecs",
        version = "scaleout-build-codebuild-runner 1.0.1",
        mixinStandardHelpOptions = true,
        subcommands = {
            ValidateCommand.class,
            PlanCommand.class,
            RunCommand.class,
            DockerEnvCommand.class
        })
public final class RunnerCli implements Callable<Integer> {

    @Option(
            names = "--region",
            scope = ScopeType.INHERIT,
            description = "AWS region for S3 and Step Functions. Default: $AWS_REGION")
    String region;

    @Option(
            names = "--json",
            scope = ScopeType.INHERIT,
            description = "Print compact JSON instead of pretty-printed output")
    boolean rawJson;

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return CliSupport.EXIT_SUCCESS;
    }

    public static void main(String[] args) {
        CommandLine commandLine = new CommandLine(new RunnerCli());
        commandLine.setExecutionExceptionHandler(errorHandler());
        commandLine.setParameterExceptionHandler((exception, parameters) -> {
            commandLine.getErr().println("error: " + exception.getMessage());
            commandLine.usage(commandLine.getErr());
            return CliSupport.EXIT_VALIDATION;
        });
        int exit = commandLine.execute(args);
        System.exit(exit);
    }

    private static IExecutionExceptionHandler errorHandler() {
        return (exception, commandLine, parseResult) -> {
            int exitCode = exception instanceof CliException cliException
                    ? cliException.exitCode()
                    : CliSupport.EXIT_INTERNAL;
            String message = exception.getMessage();
            commandLine.getErr().println("error: "
                    + (message == null || message.isBlank()
                            ? exception.getClass().getSimpleName()
                            : message));
            if (exitCode == CliSupport.EXIT_INTERNAL && !(exception instanceof CliException)) {
                exception.printStackTrace(commandLine.getErr());
            }
            return exitCode;
        };
    }
}