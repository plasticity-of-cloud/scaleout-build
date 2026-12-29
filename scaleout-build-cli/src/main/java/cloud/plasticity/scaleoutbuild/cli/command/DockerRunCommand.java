/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.cli.command;

import cloud.plasticity.scaleoutbuild.controlplane.api.client.DockerLocalProxy;
import cloud.plasticity.scaleoutbuild.controlplane.api.client.DockerSessionClient;
import cloud.plasticity.scaleoutbuild.controlplane.api.client.DockerSessionTokenSupplier;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

/**
 * Runs one command with {@code DOCKER_HOST} pointing at a loopback proxy for a dedicated MicroVM.
 *
 * <pre>
 * scaleout docker run -- docker build -t registry.example.com/app:1.0 .
 * scaleout docker run -- sh -c 'docker build -t app:1.0 . &amp;&amp; docker push app:1.0'
 * </pre>
 *
 * <p>No Maven or local Docker daemon is required. The command itself is the only child process; the
 * proxy and the control-plane session live in this CLI process and are torn down when it exits.
 */
@Command(
        name = "run",
        description = "Run a Docker CLI command against a remote Scaleout MicroVM",
        mixinStandardHelpOptions = true)
public final class DockerRunCommand implements Callable<Integer> {

    @ParentCommand
    DockerCommand docker;

    @Option(
            names = "--function-arn",
            description = "Docker session Lambda ARN. Default: $SCALEOUT_DOCKER_SESSION_FUNCTION_ARN",
            defaultValue = "${SCALEOUT_DOCKER_SESSION_FUNCTION_ARN:}")
    String functionArn;

    @Option(
            names = "--wait-seconds",
            description = "How long to wait for the remote Docker daemon (default: ${DEFAULT-VALUE})",
            defaultValue = "120")
    int waitSeconds;

    @Parameters(
            index = "0..*",
            arity = "1..*",
            paramLabel = "COMMAND",
            description = "Command to run, normally after --")
    List<String> command;

    @Override
    public Integer call() {
        String sessionFunctionArn = functionArn;
        if (sessionFunctionArn == null || sessionFunctionArn.isBlank()) {
            sessionFunctionArn = System.getenv("SCALEOUT_DOCKER_SESSION_FUNCTION_ARN");
        }
        if (sessionFunctionArn == null || sessionFunctionArn.isBlank()) {
            throw new IllegalArgumentException(
                    "Missing --function-arn or SCALEOUT_DOCKER_SESSION_FUNCTION_ARN");
        }
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("a Docker command is required after --");
        }

        String region = docker.parent.regionName();
        try (DockerSessionClient sessions = new DockerSessionClient(sessionFunctionArn, region)) {
            String sessionId = null;
            try {
                DockerSessionClient.Session created = sessions.create();
                sessionId = created.sessionId();
                DockerSessionClient.Session ready = sessions.awaitToken(
                        sessionId, Duration.ofSeconds(waitSeconds));
                DockerSessionTokenSupplier tokens =
                        new DockerSessionTokenSupplier(sessions, sessionId, ready);
                try (DockerLocalProxy proxy = new DockerLocalProxy(ready.endpoint(), tokens)) {
                    proxy.start();
                    ProcessBuilder process = new ProcessBuilder(command);
                    process.environment().put("DOCKER_HOST", proxy.dockerHost());
                    process.environment().remove("DOCKER_TLS_VERIFY");
                    process.environment().remove("DOCKER_CERT_PATH");
                    process.inheritIO();
                    Process running = process.start();
                    return running.waitFor();
                }
            } finally {
                if (sessionId != null) {
                    sessions.close(sessionId);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("failed to run Docker command: " + e.getMessage(), e);
        }
    }
}