/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import ai.codriverlabs.scaleoutbuild.codebuild.gateway.DockerGatewayConfig;
import java.util.UUID;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;

/**
 * Prints the environment for a single-command Docker build.
 *
 * <pre>
 * eval "$(scaleout-codebuild docker-env \
 *   --gateway docker-build.example.com \
 *   --token-secret-arn arn:aws:secretsmanager:...)"
 * docker build -t registry.example.com/app:tag .
 * </pre>
 *
 * <p>If {@code SCALEOUT_DOCKER_TOKEN} is already present in the environment, {@code
 * --token-secret-arn} may be omitted and no AWS API call is made. That is the zero-IAM path for a
 * Kiro Web/Cloud test session: inject the token as a secret and keep the session's IAM role free of
 * Secrets Manager permissions. The emitted {@code DOCKER_HOST} still contains the token, so it
 * must be captured with {@code eval} and never logged.
 *
 * <p>The generated session id isolates this shell's Docker daemon. Re-run the command for a fresh
 * daemon; keep the same environment for a build followed by {@code docker push}.
 */
@Command(
        name = "docker-env",
        description = "Print DOCKER_HOST and TLS settings for a remote Scaleout Docker session",
        mixinStandardHelpOptions = true)
public final class DockerEnvCommand implements Callable<Integer> {

    @ParentCommand
    RunnerCli parent;

    @Option(names = "--gateway", required = true,
            description = "Gateway host or URL, with or without tcp:// and :443")
    String gateway;

    @Option(names = "--token-secret-arn",
            description = "Secrets Manager ARN containing the deployment token. "
                    + "Optional when SCALEOUT_DOCKER_TOKEN is set")
    String tokenSecretArn;

    @Option(names = "--session-id",
            description = "Session id to reuse. Default: a fresh random UUID")
    String sessionId;

    @Override
    public Integer call() {
        String token = tokenFromEnvironment();
        if (token == null) {
            if (tokenSecretArn == null || tokenSecretArn.isBlank()) {
                throw new CliException(CliSupport.EXIT_VALIDATION,
                        "set SCALEOUT_DOCKER_TOKEN or pass --token-secret-arn");
            }
            token = tokenFromSecretsManager();
        }

        String session = sessionId == null || sessionId.isBlank()
                ? UUID.randomUUID().toString()
                : sessionId.trim();
        if (!session.matches("[A-Za-z0-9_-]{8,128}")) {
            throw new CliException(CliSupport.EXIT_VALIDATION,
                    "session id must be 8..128 letters, digits, '_' or '-'");
        }
        String endpoint = normalizeGateway(gateway);
        String path = "/" + token + "/" + session;
        System.out.println("# Scaleout Docker session: " + session);
        System.out.println("export DOCKER_HOST='" + shellQuote(endpoint + path) + "'");
        System.out.println("export DOCKER_TLS_VERIFY=1");
        System.out.println("# Run docker build/push while this environment is active.");
        return CliSupport.EXIT_SUCCESS;
    }

    private static String tokenFromEnvironment() {
        String token = System.getenv("SCALEOUT_DOCKER_TOKEN");
        return token == null || token.isBlank() ? null : token.trim();
    }

    private String tokenFromSecretsManager() {
        try (SecretsManagerClient secrets = SecretsManagerClient.builder()
                .region(Region.of(AwsClients.regionName(parent == null ? null : parent.region)))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build()) {
            String secret = secrets.getSecretValue(GetSecretValueRequest.builder()
                    .secretId(tokenSecretArn).build()).secretString();
            return DockerGatewayConfig.tokenFromSecretString(secret);
        } catch (RuntimeException e) {
            throw new CliException(CliSupport.EXIT_INTERNAL,
                    "failed to read Docker gateway token: " + e.getMessage());
        }
    }

    private static String normalizeGateway(String value) {
        String result = value.trim();
        if (result.startsWith("https://")) {
            result = "tcp://" + result.substring("https://".length());
        } else if (!result.startsWith("tcp://")) {
            result = "tcp://" + result;
        }
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        String authority = result.substring("tcp://".length());
        if (authority.indexOf(':') < 0) {
            result = result + ":443";
        }
        return result;
    }

    private static String shellQuote(String value) {
        return value.replace("'", "'\\''");
    }
}