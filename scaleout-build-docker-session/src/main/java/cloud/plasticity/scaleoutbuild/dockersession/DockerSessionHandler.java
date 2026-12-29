/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession;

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
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.IdlePolicy;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.PortSpecification;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;

/**
 * IAM-invoked control-plane for one Docker daemon running in one Lambda MicroVM.
 *
 * <p>The handler never handles Docker API bytes or build context. A caller invokes {@code create},
 * then {@code refresh} to receive a port-8080 ingress token; a loopback proxy on the caller's
 * machine sends Docker's HTTP traffic directly to the MicroVM endpoint. {@code close} terminates
 * the VM and deletes its DynamoDB session record. The MicroVM maximum duration remains the cleanup
 * backstop if a client process dies before close.
 *
 * <p>This function deliberately has no Function URL. IAM authorization on {@code InvokeFunction}
 * is the only caller permission required; its execution role contains all MicroVM and DynamoDB
 * permissions.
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
        this(LambdaMicrovmsClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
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
        String action = text(input == null ? null : input.get("action"));
        return switch (action) {
            case "create" -> create();
            case "refresh", "token" -> refresh(required(input.get(SESSION_ID), SESSION_ID));
            case "close" -> close(required(input.get(SESSION_ID), SESSION_ID));
            default -> throw new IllegalArgumentException(
                    "Unsupported action '" + action + "'. Expected create, refresh, or close.");
        };
    }

    private Map<String, Object> create() {
        requireConfiguration();
        String sessionId = UUID.randomUUID().toString();
        long expiresEpochSecond = Instant.now().getEpochSecond() + maxSessionSeconds;
        RunMicrovmRequest.Builder request = RunMicrovmRequest.builder()
                .imageIdentifier(imageArn)
                .imageVersion(imageVersion)
                .executionRoleArn(executionRoleArn)
                .ingressNetworkConnectors(List.of(httpIngressArn))
                // The Docker image starts dockerd itself; it has no application run hook.
                .runHookPayload("{}")
                .idlePolicy(IdlePolicy.builder()
                        .maxIdleDurationSeconds(maxSessionSeconds)
                        .suspendedDurationSeconds(0)
                        .autoResumeEnabled(false)
                        .build())
                .maximumDurationInSeconds(maxSessionSeconds)
                .clientToken(UUID.nameUUIDFromBytes(sessionId.getBytes(StandardCharsets.UTF_8)).toString());
        if (!vpcEgressConnectorArn.isBlank()) {
            request.egressNetworkConnectors(List.of(vpcEgressConnectorArn));
        }
        if (!logGroupName.isBlank()) {
            request.logging(Logging.builder().cloudWatch(CloudWatchLogging.builder()
                    .logGroup(logGroupName).logStream("docker-session-" + sessionId).build()).build());
        }
        RunMicrovmResponse response = microvms.runMicrovm(request.build());
        String microvmId = required(response.microvmId(), "RunMicrovm microvmId");
        putSession(sessionId, microvmId, response.endpoint(), expiresEpochSecond);
        return Map.of(SESSION_ID, sessionId, MICROVM_ID, microvmId,
                ENDPOINT, nullToEmpty(response.endpoint()),
                EXPIRES_AT, Instant.ofEpochSecond(expiresEpochSecond).toString(), "state", "STARTING");
    }

    private Map<String, Object> refresh(String sessionId) {
        Map<String, AttributeValue> item = session(sessionId);
        String microvmId = required(item.get(MICROVM_ID), MICROVM_ID);
        var current = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(microvmId).build());
        MicrovmState state = current.state();
        String stateName = state == null ? "UNKNOWN" : state.toString();
        if (state == MicrovmState.TERMINATED || state == MicrovmState.TERMINATING
                || state == MicrovmState.SUSPENDED || state == MicrovmState.SUSPENDING) {
            throw new IllegalStateException("Docker session MicroVM is " + stateName);
        }
        String endpoint = current.endpoint();
        if (endpoint == null || endpoint.isBlank()) {
            endpoint = text(item.get(ENDPOINT));
        }
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException("Docker session MicroVM has no endpoint yet");
        }
        var token = microvms.createMicrovmAuthToken(CreateMicrovmAuthTokenRequest.builder()
                .microvmIdentifier(microvmId)
                .expirationInMinutes(60)
                .allowedPorts(PortSpecification.builder().port(8080).build())
                .build());
        String authToken = token.authToken() == null ? null : token.authToken().get("X-aws-proxy-auth");
        if (authToken == null && token.authToken() != null && !token.authToken().isEmpty()) {
            authToken = token.authToken().values().iterator().next();
        }
        if (authToken == null || authToken.isBlank()) {
            throw new IllegalStateException("CreateMicrovmAuthToken returned no token");
        }
        return Map.of(SESSION_ID, sessionId, MICROVM_ID, microvmId, ENDPOINT, endpoint,
                "authToken", authToken, EXPIRES_AT, item.get(EXPIRES_AT).s(), "state", stateName);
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
                // Idempotent close. Maximum duration is the eventual cleanup backstop.
            }
        }
        dynamoDb.deleteItem(DeleteItemRequest.builder().tableName(tableName)
                .key(Map.of(SESSION_ID, AttributeValue.builder().s(sessionId).build())).build());
        return Map.of(SESSION_ID, sessionId, "state", "TERMINATED");
    }

    private void putSession(String sessionId, String microvmId, String endpoint, long expiresAt) {
        Map<String, AttributeValue> item = new LinkedHashMap<>();
        item.put(SESSION_ID, AttributeValue.builder().s(sessionId).build());
        item.put(MICROVM_ID, AttributeValue.builder().s(microvmId).build());
        if (endpoint != null && !endpoint.isBlank()) {
            item.put(ENDPOINT, AttributeValue.builder().s(endpoint).build());
        }
        item.put(EXPIRES_AT, AttributeValue.builder().s(Instant.ofEpochSecond(expiresAt).toString()).build());
        // DynamoDB TTL is best-effort; the MicroVM's maximum duration is enforced independently.
        item.put(TTL, AttributeValue.builder().n(Long.toString(expiresAt + 86_400L)).build());
        dynamoDb.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
    }

    private Map<String, AttributeValue> session(String sessionId) {
        Map<String, AttributeValue> item = getSession(sessionId);
        if (item.isEmpty()) {
            throw new IllegalArgumentException("Docker session not found: " + sessionId);
        }
        return item;
    }

    private Map<String, AttributeValue> getSession(String sessionId) {
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder().tableName(tableName)
                .consistentRead(true)
                .key(Map.of(SESSION_ID, AttributeValue.builder().s(sessionId).build())).build()).item();
        return item == null ? Map.of() : item;
    }

    private void requireConfiguration() {
        for (Map.Entry<String, String> entry : Map.of(
                "image ARN", imageArn, "image version", imageVersion, "execution role ARN", executionRoleArn,
                "HTTP ingress connector ARN", httpIngressArn, "session table", tableName).entrySet()) {
            if (entry.getValue() == null || entry.getValue().isBlank()) {
                throw new IllegalStateException("Docker sessions are not configured: " + entry.getKey() + " missing");
            }
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value.trim();
    }

    private static int intEnv(String name, int defaultValue) {
        String value = env(name);
        return value.isBlank() ? defaultValue : Integer.parseInt(value);
    }

    private static String text(Object value) {
        if (value instanceof AttributeValue attributeValue) {
            return attributeValue.s();
        }
        return value == null ? "" : String.valueOf(value);
    }

    private static String required(Object value, String name) {
        String valueText = text(value).trim();
        if (valueText.isBlank()) {
            throw new IllegalArgumentException("Missing required field: " + name);
        }
        return valueText;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
