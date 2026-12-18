/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

/**
 * Builds the job's process environment, resolving parameter-store and Secrets Manager references
 * inside the worker. Resolved values are registered with the log masker immediately.
 */
public final class EnvironmentResolver {

    private static final ObjectMapper MAPPER = Json.jsonMapper();

    private EnvironmentResolver() {
    }

    public static Map<String, String> resolve(ExecutionPlan plan, Path sourceDirectory,
            String runId, String jobId, String startedAt, SecretMasker masker) {
        Map<String, String> environment = new LinkedHashMap<>(System.getenv());
        ExecutionPlan.Environment configured = plan.environment();
        Map<String, String> variables = configured == null || configured.variables() == null
                ? Map.of() : configured.variables();
        Map<String, String> parameterStore = configured == null
                || configured.parameterStore() == null
                ? Map.of() : configured.parameterStore();
        Map<String, String> secretsManager = configured == null
                || configured.secretsManager() == null
                ? Map.of() : configured.secretsManager();

        for (Map.Entry<String, String> entry : new TreeMap<>(variables).entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                environment.put(entry.getKey(), entry.getValue());
            }
        }

        boolean needsSsm = !parameterStore.isEmpty();
        boolean needsSecrets = !secretsManager.isEmpty();
        try (SsmClient ssm = needsSsm ? newSsmClient() : null;
                SecretsManagerClient secrets = needsSecrets ? newSecretsClient() : null) {
            for (Map.Entry<String, String> entry : new TreeMap<>(parameterStore).entrySet()) {
                String value = resolveParameter(ssm, entry.getKey(), entry.getValue());
                environment.put(entry.getKey(), value);
                masker.addSecret(value);
            }
            for (Map.Entry<String, String> entry : new TreeMap<>(secretsManager).entrySet()) {
                String value = resolveSecret(secrets, entry.getKey(), entry.getValue());
                environment.put(entry.getKey(), value);
                masker.addSecret(value);
            }
        }
        String effectiveRunId = runId == null ? "unknown" : runId;
        String effectiveJobId = jobId == null ? "main" : jobId;
        String sourceVersion = plan.source() == null || plan.source().sha256() == null
                ? "" : plan.source().sha256();
        // Runner-owned values are written last so a buildspec variable cannot redefine the
        // runner's identity or source directory.
        environment.put("CODEBUILD_BUILD_ID", effectiveRunId + ":" + effectiveJobId);
        environment.put("CODEBUILD_BUILD_ARN", effectiveRunId + "/" + effectiveJobId);
        environment.put("CODEBUILD_BUILD_NUMBER",
                System.getenv().getOrDefault("SCALEOUT_BUILD_ATTEMPT", "1"));
        environment.put("CODEBUILD_BUILD_SUCCEEDING", "1");
        environment.put("CODEBUILD_SRC_DIR", sourceDirectory.toString());
        environment.put("CODEBUILD_START_TIME", startedAt);
        environment.put("CODEBUILD_RESOLVED_SOURCE_VERSION", sourceVersion);
        environment.put("CODEBUILD_INITIATOR",
                System.getenv().getOrDefault("SCALEOUT_RUNNER_INITIATOR", "scaleout-codebuild"));
        masker.addCredentialEnvironment();
        return environment;
    }

    private static SsmClient newSsmClient() {
        return SsmClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
    }

    private static SecretsManagerClient newSecretsClient() {
        return SecretsManagerClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
    }

    private static String resolveParameter(SsmClient ssm, String variableName, String reference) {
        if (reference == null || reference.isBlank()) {
            throw new WorkerException("parameter-store variable '" + variableName
                    + "' has an empty parameter name");
        }
        try {
            String value = ssm.getParameter(GetParameterRequest.builder()
                    .name(reference)
                    .withDecryption(true)
                    .build()).parameter().value();
            if (value == null) {
                throw new WorkerException("parameter-store variable '" + variableName
                        + "' resolved to no value");
            }
            return value;
        } catch (WorkerException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new WorkerException("Failed to resolve parameter-store variable '"
                    + variableName + "': " + e.getMessage(), e);
        }
    }

    private static String resolveSecret(SecretsManagerClient secrets, String variableName,
            String reference) {
        if (reference == null || reference.isBlank()) {
            throw new WorkerException("secrets-manager variable '" + variableName
                    + "' has an empty secret reference");
        }
        SecretReference parsed = SecretReference.parse(reference);
        GetSecretValueRequest.Builder request = GetSecretValueRequest.builder()
                .secretId(parsed.secretId());
        if (!parsed.versionId().isEmpty()) {
            request.versionId(parsed.versionId());
        } else if (!parsed.versionStage().isEmpty()) {
            request.versionStage(parsed.versionStage());
        }
        try {
            GetSecretValueResponse response = secrets.getSecretValue(request.build());
            String value = response.secretString();
            if (value == null) {
                if (response.secretBinary() == null) {
                    throw new WorkerException("secrets-manager variable '" + variableName
                            + "' has neither SecretString nor SecretBinary");
                }
                value = StandardCharsets.UTF_8.decode(response.secretBinary().asByteBuffer())
                        .toString();
            }
            if (!parsed.jsonKey().isEmpty()) {
                value = extractJsonKey(value, parsed.jsonKey(), variableName);
            }
            return value;
        } catch (WorkerException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new WorkerException("Failed to resolve secrets-manager variable '"
                    + variableName + "': " + e.getMessage(), e);
        }
    }

    private static String extractJsonKey(String secret, String jsonKey, String variableName) {
        try {
            JsonNode root = MAPPER.readTree(secret);
            JsonNode value = root.get(jsonKey);
            if (value == null) {
                String pointer = jsonKey.startsWith("/") ? jsonKey : "/" + jsonKey.replace("~", "~0")
                        .replace("/", "~1");
                value = root.at(pointer);
            }
            if (value == null || value.isMissingNode() || value.isNull()) {
                throw new WorkerException("secrets-manager variable '" + variableName
                        + "' has no JSON key '" + jsonKey + "'");
            }
            return value.isTextual() ? value.textValue() : value.toString();
        } catch (WorkerException e) {
            throw e;
        } catch (Exception e) {
            throw new WorkerException("secrets-manager variable '" + variableName
                    + "' is not valid JSON, so key '" + jsonKey
                    + "' cannot be read (the secret value is omitted from this diagnostic)");
        }
    }

    /**
     * Parses CodeBuild's {@code secret-id:json-key:version-stage:version-id} form. Secret ARNs
     * contain colons themselves, so the first seven ARN components are treated as the ID.
     */
    record SecretReference(String secretId, String jsonKey, String versionStage,
            String versionId) {

        static SecretReference parse(String reference) {
            String[] parts = reference.split(":", -1);
            String secretId;
            String jsonKey = "";
            String versionStage = "";
            String versionId = "";
            if (reference.startsWith("arn:")) {
                if (parts.length < 7) {
                    throw new WorkerException("Invalid Secrets Manager ARN: " + reference);
                }
                secretId = String.join(":", java.util.Arrays.copyOfRange(parts, 0, 7));
                if (parts.length > 7) {
                    jsonKey = parts[7];
                }
                if (parts.length > 8) {
                    versionStage = parts[8];
                }
                if (parts.length > 9) {
                    versionId = parts[9];
                }
                if (parts.length > 10) {
                    throw new WorkerException("Invalid Secrets Manager reference: " + reference);
                }
            } else {
                secretId = parts[0];
                if (parts.length > 1) {
                    jsonKey = parts[1];
                }
                if (parts.length > 2) {
                    versionStage = parts[2];
                }
                if (parts.length > 3) {
                    versionId = parts[3];
                }
                if (parts.length > 4) {
                    throw new WorkerException("Invalid Secrets Manager reference: " + reference);
                }
            }
            if (secretId.isEmpty()) {
                throw new WorkerException("Invalid Secrets Manager reference: " + reference);
            }
            return new SecretReference(secretId, jsonKey, versionStage, versionId);
        }
    }
}