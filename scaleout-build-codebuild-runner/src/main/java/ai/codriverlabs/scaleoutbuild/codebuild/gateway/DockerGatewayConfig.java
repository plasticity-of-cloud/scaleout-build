/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;

/**
 * Process configuration for the public Docker build gateway.
 *
 * <p>The gateway is deliberately configured only from deployment-owned values. A Docker caller
 * cannot choose the MicroVM image, execution role, network connector, or session lifetime.
 */
public record DockerGatewayConfig(
        int port,
        String token,
        String tokenSecretArn,
        String sessionTable,
        String imageArn,
        String imageVersion,
        String executionRoleArn,
        String httpIngressConnectorArn,
        String vpcEgressConnectorArn,
        String logGroupName,
        String localUpstreamUrl,
        int maxSessionSeconds,
        int idleSessionSeconds) {

    private static final int DEFAULT_PORT = 8080;
    private static final int DEFAULT_MAX_SESSION_SECONDS = 7200;
    private static final int DEFAULT_IDLE_SESSION_SECONDS = 900;

    public static DockerGatewayConfig fromEnvironment() {
        Map<String, String> env = System.getenv();
        return new DockerGatewayConfig(
                intValue(env, "SCALEOUT_DOCKER_GATEWAY_PORT", DEFAULT_PORT),
                text(env.get("SCALEOUT_DOCKER_GATEWAY_TOKEN")),
                text(env.get("SCALEOUT_DOCKER_GATEWAY_TOKEN_SECRET_ARN")),
                text(env.get("SCALEOUT_DOCKER_SESSION_TABLE")),
                text(env.get("SCALEOUT_DOCKER_MICROVM_IMAGE_ARN")),
                text(env.get("SCALEOUT_DOCKER_MICROVM_IMAGE_VERSION")),
                text(env.get("SCALEOUT_DOCKER_MICROVM_EXECUTION_ROLE_ARN")),
                text(env.get("SCALEOUT_DOCKER_MICROVM_HTTP_INGRESS_ARN")),
                text(env.get("SCALEOUT_DOCKER_MICROVM_VPC_EGRESS_CONNECTOR_ARN")),
                text(env.get("SCALEOUT_DOCKER_MICROVM_LOG_GROUP")),
                text(env.get("SCALEOUT_DOCKER_GATEWAY_LOCAL_UPSTREAM_URL")),
                intValue(env, "SCALEOUT_DOCKER_SESSION_MAX_SECONDS", DEFAULT_MAX_SESSION_SECONDS),
                intValue(env, "SCALEOUT_DOCKER_SESSION_IDLE_SECONDS",
                        DEFAULT_IDLE_SESSION_SECONDS));
    }

    public DockerGatewayConfig {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("SCALEOUT_DOCKER_GATEWAY_PORT must be 1..65535");
        }
        if (maxSessionSeconds < 60) {
            throw new IllegalArgumentException("SCALEOUT_DOCKER_SESSION_MAX_SECONDS must be >= 60");
        }
        if (idleSessionSeconds < 30 || idleSessionSeconds > maxSessionSeconds) {
            throw new IllegalArgumentException(
                    "SCALEOUT_DOCKER_SESSION_IDLE_SECONDS must be 30..maxSessionSeconds");
        }
        if (token.isBlank() && tokenSecretArn.isBlank()) {
            throw new IllegalArgumentException(
                    "Set SCALEOUT_DOCKER_GATEWAY_TOKEN or SCALEOUT_DOCKER_GATEWAY_TOKEN_SECRET_ARN");
        }
        if (localUpstreamUrl.isBlank()) {
            require("SCALEOUT_DOCKER_MICROVM_IMAGE_ARN", imageArn);
            require("SCALEOUT_DOCKER_MICROVM_IMAGE_VERSION", imageVersion);
            require("SCALEOUT_DOCKER_MICROVM_EXECUTION_ROLE_ARN", executionRoleArn);
            require("SCALEOUT_DOCKER_MICROVM_HTTP_INGRESS_ARN", httpIngressConnectorArn);
        }
    }

    /**
     * Resolves the deployment bearer token without ever putting it in a command line. The local
     * environment form exists for a loopback smoke test; deployed gateways read Secrets Manager.
     */
    public String resolveToken() {
        if (!token.isBlank()) {
            return token;
        }
        try (SecretsManagerClient secrets = SecretsManagerClient.builder().build()) {
            String secret = secrets.getSecretValue(GetSecretValueRequest.builder()
                    .secretId(tokenSecretArn).build()).secretString();
            return tokenFromSecretString(secret);
        }
    }

    public static String tokenFromSecretString(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Docker gateway token secret is empty");
        }
        String trimmed = secret.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode root = Json.jsonMapper().readTree(trimmed);
                JsonNode token = root.get("token");
                if (token != null && token.isTextual() && !token.textValue().isBlank()) {
                    return token.textValue();
                }
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Docker gateway token secret is not valid JSON", e);
            }
        }
        return trimmed;
    }

    private static void require(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required environment variable " + name);
        }
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static int intValue(Map<String, String> env, String name, int defaultValue) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }
}