/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.service;

import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentity;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.config.DockerControlPlaneConfig;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.resource.DockerLeaseResponse;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DefaultDockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseLimits;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CloudWatchLogging;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.IdlePolicy;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.PortSpecification;
import software.amazon.awssdk.services.lambdamicrovms.model.ResumeMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.SuspendMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;

/** Community lifecycle implementation. Pro replaces its policy and persistence behavior. */
@ApplicationScoped
public class CommunityDockerLeaseService {
    private static final String ID = "leaseId";
    private static final String CALLER = "callerKey";
    private static final String NAME = "leaseName";
    private static final String MICROVM = "microvmId";
    private static final String ENDPOINT = "endpoint";
    private static final String STATE = "state";
    private static final String EXPIRES = "expiresAt";
    private static final String VERSION = "version";
    private static final String TTL = "ttl";

    private final DockerControlPlaneConfig config;
    private final DynamoDbClient dynamo;
    private final LambdaMicrovmsClient microvms;
    private final DockerLeasePolicy policy;

    @Inject
    public CommunityDockerLeaseService(DockerControlPlaneConfig config) {
        this(config, DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                LambdaMicrovmsClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                new DefaultDockerLeasePolicy());
    }

    CommunityDockerLeaseService(DockerControlPlaneConfig config, DynamoDbClient dynamo,
                                LambdaMicrovmsClient microvms, DockerLeasePolicy policy) {
        this.config = config;
        this.dynamo = dynamo;
        this.microvms = microvms;
        this.policy = policy;
    }

    public DockerLeaseResponse create(CallerIdentity caller) {
        DockerLeaseSubject subject = subject(caller);
        DockerLeasePolicy.LeaseAuthorization authorization = policy.authorizeCreate(subject,
                DefaultDockerLeasePolicy.DEFAULT_LEASE_NAME);
        if (!authorization.permitted()) throw new SecurityException("Docker lease creation is not permitted");
        DockerLeaseLimits limits = authorization.limits();
        String leaseId = deterministicId(subject.callerKey(), DefaultDockerLeasePolicy.DEFAULT_LEASE_NAME);
        Instant now = Instant.now();
        Instant expires = now.plus(limits.maximumLifetime());
        Map<String, AttributeValue> item = new LinkedHashMap<>();
        item.put(ID, text(leaseId)); item.put(CALLER, text(subject.callerKey()));
        item.put(NAME, text(DefaultDockerLeasePolicy.DEFAULT_LEASE_NAME));
        item.put(STATE, text("CREATING")); item.put(EXPIRES, text(expires.toString()));
        item.put(VERSION, number(0)); item.put(TTL, number(expires.plusSeconds(86400).getEpochSecond()));
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(config.sessionsTable()).item(item)
                    .conditionExpression("attribute_not_exists(#id)")
                    .expressionAttributeNames(Map.of("#id", ID)).build());
        } catch (ConditionalCheckFailedException duplicate) {
            return status(owned(leaseId, subject));
        }
        try {
            RunMicrovmRequest.Builder launch = RunMicrovmRequest.builder()
                    .imageIdentifier(config.imageArn()).imageVersion(config.imageVersion())
                    .executionRoleArn(config.executionRoleArn())
                    .ingressNetworkConnectors(List.of(config.httpIngressArn()))
                    .runHookPayload("{}")
                    .idlePolicy(IdlePolicy.builder()
                            .maxIdleDurationSeconds((int) limits.idleSuspendAfter().toSeconds())
                            .suspendedDurationSeconds((int) limits.suspendedRetention().toSeconds())
                            .autoResumeEnabled(false).build())
                    .maximumDurationInSeconds((int) limits.maximumLifetime().toSeconds())
                    .clientToken(UUID.nameUUIDFromBytes(leaseId.getBytes(StandardCharsets.UTF_8)).toString());
            config.vpcEgressConnectorArn().filter(value -> !value.isBlank())
                    .ifPresent(value -> launch.egressNetworkConnectors(List.of(value)));
            config.logGroupName().filter(value -> !value.isBlank()).ifPresent(value -> launch.logging(
                    Logging.builder().cloudWatch(CloudWatchLogging.builder()
                            .logGroup(value).logStream("docker-lease-" + leaseId).build()).build()));
            var result = microvms.runMicrovm(launch.build());
            update(leaseId, 0, "CREATING", "RUNNING", Map.of(MICROVM, result.microvmId(), ENDPOINT,
                    result.endpoint() == null ? "" : result.endpoint()));
        } catch (RuntimeException failure) {
            update(leaseId, 0, "CREATING", "FAILED", Map.of());
            throw failure;
        }
        return status(owned(leaseId, subject));
    }

    public DockerLeaseResponse token(String leaseId, CallerIdentity caller) {
        Map<String, AttributeValue> item = reconcile(owned(leaseId, subject(caller)));
        ensureNotExpired(item);
        if (!"RUNNING".equals(value(item, STATE))) throw new IllegalStateException("lease is not running");
        var live = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        if (live.state() != MicrovmState.RUNNING) throw new IllegalStateException("MicroVM is " + live.state());
        var token = microvms.createMicrovmAuthToken(CreateMicrovmAuthTokenRequest.builder()
                .microvmIdentifier(value(item, MICROVM)).expirationInMinutes(60)
                .allowedPorts(PortSpecification.builder().port(8080).build()).build());
        String auth = token.authToken().get("X-aws-proxy-auth");
        if (auth == null || auth.isBlank()) throw new IllegalStateException("MicroVM did not issue an ingress token");
        return new DockerLeaseResponse(leaseId, endpoint(item, live.endpoint()), "RUNNING", Instant.parse(value(item, EXPIRES)), auth);
    }

    public DockerLeaseResponse resume(String leaseId, CallerIdentity caller) {
        Map<String, AttributeValue> item = owned(leaseId, subject(caller));
        ensureNotExpired(item);
        if (!"SUSPENDED".equals(value(item, STATE))) throw new IllegalStateException("lease is not suspended");
        long version = Long.parseLong(value(item, VERSION));
        update(leaseId, version, "SUSPENDED", "RESUMING", Map.of());
        microvms.resumeMicrovm(ResumeMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        return status(owned(leaseId, subject(caller)));
    }

    public DockerLeaseResponse suspend(String leaseId, CallerIdentity caller) {
        Map<String, AttributeValue> item = owned(leaseId, subject(caller));
        if (!"RUNNING".equals(value(item, STATE))) throw new IllegalStateException("lease is not running");
        long version = Long.parseLong(value(item, VERSION));
        update(leaseId, version, "RUNNING", "SUSPENDING", Map.of());
        microvms.suspendMicrovm(SuspendMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        return status(owned(leaseId, subject(caller)));
    }

    public DockerLeaseResponse close(String leaseId, CallerIdentity caller) {
        Map<String, AttributeValue> item = owned(leaseId, subject(caller));
        String current = value(item, STATE);
        if (!"TERMINATED".equals(current)) {
            long version = Long.parseLong(value(item, VERSION));
            update(leaseId, version, current, "TERMINATING", Map.of());
            microvms.terminateMicrovm(TerminateMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
            Map<String, AttributeValue> transitioning = owned(leaseId, subject(caller));
            update(leaseId, Long.parseLong(value(transitioning, VERSION)), "TERMINATING", "TERMINATED", Map.of());
        }
        return status(owned(leaseId, subject(caller)));
    }

    private Map<String, AttributeValue> owned(String leaseId, DockerLeaseSubject subject) {
        Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder().tableName(config.sessionsTable())
                .consistentRead(true).key(Map.of(ID, text(leaseId))).build()).item();
        if (item == null || item.isEmpty() || !subject.callerKey().equals(value(item, CALLER))) {
            throw new IllegalArgumentException("Docker lease not found");
        }
        return item;
    }

    private void update(String id, long version, String expectedState, String nextState, Map<String, String> values) {
        Map<String, String> names = new LinkedHashMap<>(Map.of("#state", STATE, "#version", VERSION));
        Map<String, AttributeValue> attributes = new LinkedHashMap<>(Map.of(":expected", text(expectedState),
                ":next", text(nextState), ":version", number(version), ":nextVersion", number(version + 1)));
        StringBuilder expression = new StringBuilder("SET #state = :next, #version = :nextVersion");
        int index = 0;
        for (var entry : values.entrySet()) {
            String key = "#v" + index; String value = ":v" + index++;
            names.put(key, entry.getKey()); attributes.put(value, text(entry.getValue()));
            expression.append(", ").append(key).append(" = ").append(value);
        }
        dynamo.updateItem(UpdateItemRequest.builder().tableName(config.sessionsTable()).key(Map.of(ID, text(id)))
                .updateExpression(expression.toString()).conditionExpression("#state = :expected AND #version = :version")
                .expressionAttributeNames(names).expressionAttributeValues(attributes).build());
    }

    public DockerLeaseResponse status(String leaseId, CallerIdentity caller) {
        return status(reconcile(owned(leaseId, subject(caller))));
    }

    private Map<String, AttributeValue> reconcile(Map<String, AttributeValue> item) {
        String microvmId = value(item, MICROVM);
        String state = value(item, STATE);
        if (microvmId.isBlank() || (!"SUSPENDING".equals(state) && !"RESUMING".equals(state))) {
            return item;
        }
        MicrovmState actual = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(microvmId).build()).state();
        String next = "SUSPENDING".equals(state) && actual == MicrovmState.SUSPENDED ? "SUSPENDED"
                : "RESUMING".equals(state) && actual == MicrovmState.RUNNING ? "RUNNING" : null;
        if (next == null) return item;
        update(value(item, ID), Long.parseLong(value(item, VERSION)), state, next, Map.of());
        return owned(value(item, ID), new DockerLeaseSubject(value(item, CALLER), "reconciler", "reconciler"));
    }

    private DockerLeaseResponse status(Map<String, AttributeValue> item) {
        return new DockerLeaseResponse(value(item, ID), value(item, ENDPOINT), value(item, STATE),
                Instant.parse(value(item, EXPIRES)), null);
    }
    private void ensureNotExpired(Map<String, AttributeValue> item) {
        if (!Instant.parse(value(item, EXPIRES)).isAfter(Instant.now())) throw new IllegalStateException("lease has expired");
    }
    private static DockerLeaseSubject subject(CallerIdentity caller) { return new DockerLeaseSubject(caller.ownerKey(), caller.roleArn(), caller.accountId()); }
    private static String deterministicId(String caller, String name) { return UUID.nameUUIDFromBytes((caller + "\u0000" + name).getBytes(StandardCharsets.UTF_8)).toString(); }
    private static AttributeValue text(String value) { return AttributeValue.builder().s(value).build(); }
    private static AttributeValue number(long value) { return AttributeValue.builder().n(Long.toString(value)).build(); }
    private static String value(Map<String, AttributeValue> item, String name) { AttributeValue value = item.get(name); return value == null ? "" : value.s(); }
    private static String endpoint(Map<String, AttributeValue> item, String liveEndpoint) { return liveEndpoint == null || liveEndpoint.isBlank() ? value(item, ENDPOINT) : liveEndpoint; }
}
