/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CloudWatchLogging;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.IdlePolicy;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.PortSpecification;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;

/**
 * Creates short-lived Docker daemon sessions for the local proxy.
 *
 * <p>This Lambda is the control-plane half of the local-proxy design. It never sees a build context
 * or Docker API traffic. It only launches a Docker-capable MicroVM, mints a port-scoped MicroVM
 * ingress token on request, and terminates the VM when the caller closes the session.
 *
 * <p>Invocation is IAM-authorized on this function. The session id is a random, short-lived
 * capability used by the local proxy; the deployment's IAM policy remains the authorization
 * boundary for who may create sessions at all.
 */
public final class DockerSessionHandler
        implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    private static final String SESSION_ID = "sessionId";
    private static final String MICROVM_ID = "microvmId";
    private static final String ENDPOINT = "endpoint";
    private static final String EXPIRES_AT = "expiresAt";
    private static final String TTL = "ttl";

    private final LambdaMicrovmsClient microvms;
    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final String imageArn;
    private final String imageVersion;
    private final String executionRoleArn;
    private final String httpIngressArn;
    private final String vpcEgressConnectorArn;
    private final String logGroupName;
    private final int maxSessionSeconds;

    public DockerSessionHandler() {
        this(LambdaMicrovmsClient.builder()
                        .httpClient(UrlConnectionHttpClient.create())
                        .build(),
                DynamoDbClient.builder()
                        .httpClient(UrlConnectionHttpClient.create())
                        .build(),
                env("SCALEOUT_DOCKER_SESSION_TABLE"),
                env("SCALEOUT_DOCKER_MICROVM_IMAGE_ARN"),
                env("SCALEOUT_DOCKER_MICROVM_IMAGE_VERSION"),
                env("SCALEOUT_DOCKER_MICROVM_EXECUTION_ROLE_ARN"),
                env("SCALEOUT_DOCKER_MICROVM_HTTP_INGRESS_ARN"),
                env("SCALEOUT_DOCKER_MICROVM_VPC_EGRESS_CONNECTOR_ARN"),
                env("SCALEOUT_DOCKER_MICROVM_LOG_GROUP"),
                intEnv("SCALEOUT_DOCKER_SESSION_MAX_SECONDS", 7200));
    }

    DockerSessionHandler(LambdaMicrovmsClient microvms, DynamoDbClient dynamoDb,
                         String tableName, String imageArn, String imageVersion,
                         String executionRoleArn, String httpIngressArn,
                         String vpcEgressConnectorArn, String logGroupName,
                         int maxSessionSeconds) {
        this.microvms = microvms;
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.imageArn = imageArn;
        this.imageVersion = imageVersion;
        this.executionRoleArn = executionRoleArn;
        this.httpIngressArn = httpIngressArn;
        this.vpcEgressConnectorArn = vpcEgressConnectorArn;
        this.logGroupName = logGroupName;
        this.maxSessionSeconds = maxSessionSeconds;
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> input, Context context) {
        Map<String, Object> request = input == null ? Map.of() : input;
        String action = string(request.get("action"));
        return switch (action) {
            case "create" -> create();
            case "refresh", "token" -> refresh(required(request.get(SESSION_ID), SESSION_ID));
            case "close" -> close(required(request.get(SESSION_ID), SESSION_ID));
            default -> throw new IllegalArgumentException(
                    "Unsupported action '" + action + "'. Expected create, refresh, or close.");
        };
    }

    private Map<String, Object> create() {
        requireConfig();
        String sessionId = UUID.randomUUID().toString();
        long now = Instant.now().getEpochSecond();
        long expiresAt = now + maxSessionSeconds;

        RunMicrovmRequest.Builder request = RunMicrovmRequest.builder()
                .imageIdentifier(imageArn)
                .imageVersion(imageVersion)
                .executionRoleArn(executionRoleArn)
                .ingressNetworkConnectors(List.of(httpIngressArn))
                .runHookPayload("{}")
                .idlePolicy(IdlePolicy.builder()
                        .maxIdleDurationSeconds(maxSessionSeconds)
                        .suspendedDurationSeconds(0)
                        .autoResumeEnabled(false)
                        .build())
                .maximumDurationInSeconds(maxSessionSeconds)
                .clientToken(UUID.nameUUIDFromBytes(
                        sessionId.getBytes(StandardCharsets.UTF_8)).toString());
        if (!vpcEgressConnectorArn.isBlank()) {
            request.egressNetworkConnectors(List.of(vpcEgressConnectorArn));
        }
        if (!logGroupName.isBlank()) {
            request.logging(Logging.builder()
                    .cloudWatch(CloudWatchLogging.builder()
                            .logGroup(logGroupName)
                            .logStream("docker-session-" + sessionId)
                            .build())
                    .build());
        }

        RunMicrovmResponse response = microvms.runMicrovm(request.build());
        String microvmId = response.microvmId();
        if (microvmId == null || microvmId.isBlank()) {
            throw new IllegalStateException("RunMicrovm returned no microvmId");
        }
        String endpoint = response.endpoint();
        putSession(sessionId, microvmId, endpoint, expiresAt);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SESSION_ID, sessionId);
        result.put(MICROVM_ID, microvmId);
        result.put(ENDPOINT, endpoint);
        result.put(EXPIRES_AT, Instant.ofEpochSecond(expiresAt).toString());
        result.put("state", "STARTING");
        return result;
    }

    private Map<String, Object> refresh(String sessionId) {
        Map<String, AttributeValue> item = getSession(sessionId);
        if (item.isEmpty()) {
            throw new IllegalArgumentException("Docker session not found: " + sessionId);
        }
        String microvmId = required(item.get(MICROVM_ID).s(), MICROVM_ID);
        GetMicrovmResponse current = microvms.getMicrovm(GetMicrovmRequest.builder()
                .microvmIdentifier(microvmId).build());
        MicrovmState state = current.state();
        String stateName = state == null ? "UNKNOWN" : state.toString();
        if (state == MicrovmState.TERMINATED || state == MicrovmState.SUSPENDED
                || state == MicrovmState.SUSPENDING || state == MicrovmState.TERMINATING) {
            throw new IllegalStateException("Docker session MicroVM is " + stateName);
        }
        String endpoint = current.endpoint();
        if (endpoint == null || endpoint.isBlank()) {
            endpoint = text(item.get(ENDPOINT));
        }
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException("Docker session MicroVM has no endpoint yet");
        }

        CreateMicrovmAuthTokenResponse token = microvms.createMicrovmAuthToken(
                CreateMicrovmAuthTokenRequest.builder()
                        .microvmIdentifier(microvmId)
                        .expirationInMinutes(60)
                        .allowedPorts(PortSpecification.builder().port(8080).build())
                        .build());
        String tokenValue = null;
        if (token.authToken() != null && !token.authToken().isEmpty()) {
            tokenValue = token.authToken().get("X-aws-proxy-auth");
            if (tokenValue == null) {
                tokenValue = token.authToken().values().iterator().next();
            }
        }
        if (tokenValue == null || tokenValue.isBlank()) {
            throw new IllegalStateException("CreateMicrovmAuthToken returned no token");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SESSION_ID, sessionId);
        result.put(MICROVM_ID, microvmId);
        result.put(ENDPOINT, endpoint);
        result.put("authToken", tokenValue);
        result.put(EXPIRES_AT, text(item.get(EXPIRES_AT)));
        result.put("state", stateName);
        return result;
    }

    private Map<String, Object> close(String sessionId) {
        Map<String, AttributeValue> item = getSession(sessionId);
        if (item.isEmpty()) {
            return Map.of(SESSION_ID, sessionId, "state", "NOT_FOUND");
        }
        String microvmId = text(item.get(MICROVM_ID));
        if (microvmId != null && !microvmId.isBlank()) {
            try {
                microvms.terminateMicrovm(TerminateMicrovmRequest.builder()
                        .microvmIdentifier(microvmId).build());
            } catch (RuntimeException ignored) {
                // Idempotent close. The MicroVM's maximum duration is the final backstop.
            }
        }
        dynamoDb.deleteItem(DeleteItemRequest.builder()
                .tableName(tableName)
                .key(Map.of(SESSION_ID, AttributeValue.builder().s(sessionId).build()))
                .build());
        return Map.of(SESSION_ID, sessionId, "state", "TERMINATED");
    }

    private void putSession(String sessionId, String microvmId, String endpoint,
                            long expiresAt) {
        Map<String, AttributeValue> item = new LinkedHashMap<>();
        item.put(SESSION_ID, AttributeValue.builder().s(sessionId).build());
        item.put(MICROVM_ID, AttributeValue.builder().s(microvmId).build());
        if (endpoint != null) {
            item.put(ENDPOINT, AttributeValue.builder().s(endpoint).build());
        }
        item.put(EXPIRES_AT, AttributeValue.builder()
                .s(Instant.ofEpochSecond(expiresAt).toString()).build());
        item.put(TTL, AttributeValue.builder().n(Long.toString(expiresAt + 86_400L)).build());
        dynamoDb.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
    }

    private Map<String, AttributeValue> getSession(String sessionId) {
        return dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .consistentRead(true)
                .key(Map.of(SESSION_ID, AttributeValue.builder().s(sessionId).build()))
                .build()).item();
    }

    private void requireConfig() {
        if (imageArn == null || imageArn.isBlank()) {
            throw new IllegalStateException("Docker sessions are not configured: image ARN missing");
        }
        if (imageVersion == null || imageVersion.isBlank()) {
            throw new IllegalStateException("Docker sessions are not configured: image version missing");
        }
        if (executionRoleArn == null || executionRoleArn.isBlank()) {
            throw new IllegalStateException(
                    "Docker sessions are not configured: execution role ARN missing");
        }
        if (httpIngressArn == null || httpIngressArn.isBlank()) {
            throw new IllegalStateException(
                    "Docker sessions are not configured: HTTP ingress connector ARN missing");
        }
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalStateException("Docker sessions are not configured: table missing");
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.trim();
    }

    private static int intEnv(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String text(AttributeValue value) {
        return value == null ? null : value.s();
    }

    private static String required(Object value, String name) {
        String text = string(value).trim();
        if (text.isBlank()) {
            throw new IllegalArgumentException("Missing required field: " + name);
        }
        return text;
    }
}