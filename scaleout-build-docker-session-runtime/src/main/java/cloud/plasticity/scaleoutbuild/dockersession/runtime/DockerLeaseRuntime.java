/*
 * Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseLimits;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/**
 * Framework-neutral lifecycle runtime shared by the community and Pro Docker control planes.
 *
 * <p>The caller subject and policy are inputs. This class does not parse HTTP headers, select a
 * tenant, access Marketplace, or use CDI. It never persists or logs MicroVM ingress tokens.
 */
public final class DockerLeaseRuntime {
    private static final String ID = "leaseId";
    private static final String CALLER = "callerKey";
    private static final String ORGANIZATION = "organizationId";
    private static final String NAME = "leaseName";
    private static final String MICROVM = "microvmId";
    private static final String ENDPOINT = "endpoint";
    private static final String STATE = "state";
    private static final String EXPIRES = "expiresAt";
    private static final String VERSION = "version";
    private static final String TTL = "ttl";

    private final DockerLeaseRuntimeSettings settings;
    private final DynamoDbClient dynamo;
    private final LambdaMicrovmsClient microvms;
    private final DockerLeasePolicy policy;
    private final Clock clock;

    public DockerLeaseRuntime(DockerLeaseRuntimeSettings settings, DynamoDbClient dynamo,
                              LambdaMicrovmsClient microvms, DockerLeasePolicy policy) {
        this(settings, dynamo, microvms, policy, Clock.systemUTC());
    }

    DockerLeaseRuntime(DockerLeaseRuntimeSettings settings, DynamoDbClient dynamo,
                       LambdaMicrovmsClient microvms, DockerLeasePolicy policy, Clock clock) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        this.dynamo = java.util.Objects.requireNonNull(dynamo, "dynamo");
        this.microvms = java.util.Objects.requireNonNull(microvms, "microvms");
        this.policy = java.util.Objects.requireNonNull(policy, "policy");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    public DockerLeaseRuntimeView create(DockerLeaseSubject subject, String leaseName) {
        DockerLeasePolicy.LeaseAuthorization authorization = policy.authorizeCreate(subject, leaseName);
        if (!authorization.permitted()) throw new SecurityException("Docker lease creation is not permitted");
        DockerLeaseLimits limits = authorization.limits();
        String leaseId = deterministicId(subject.callerKey(), leaseName);
        Instant expiresAt = clock.instant().plus(limits.maximumLifetime());
        Map<String, AttributeValue> initial = new LinkedHashMap<>();
        initial.put(ID, text(leaseId)); initial.put(CALLER, text(subject.callerKey()));
        initial.put(ORGANIZATION, text(authorization.organizationId())); initial.put(NAME, text(leaseName));
        initial.put(STATE, text("CREATING")); initial.put(EXPIRES, text(expiresAt.toString()));
        initial.put(VERSION, number(0)); initial.put(TTL, number(expiresAt.plusSeconds(86400).getEpochSecond()));
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(settings.sessionsTable()).item(initial)
                    .conditionExpression("attribute_not_exists(#id)")
                    .expressionAttributeNames(Map.of("#id", ID)).build());
        } catch (ConditionalCheckFailedException duplicate) {
            return view(owned(leaseId, subject));
        }
        try {
            RunMicrovmRequest.Builder launch = RunMicrovmRequest.builder()
                    .imageIdentifier(settings.imageArn()).imageVersion(settings.imageVersion())
                    .executionRoleArn(settings.executionRoleArn())
                    .ingressNetworkConnectors(List.of(settings.httpIngressArn())).runHookPayload("{}")
                    .idlePolicy(IdlePolicy.builder().maxIdleDurationSeconds((int) limits.idleSuspendAfter().toSeconds())
                            .suspendedDurationSeconds((int) limits.suspendedRetention().toSeconds())
                            .autoResumeEnabled(false).build())
                    .maximumDurationInSeconds((int) limits.maximumLifetime().toSeconds())
                    .clientToken(UUID.nameUUIDFromBytes(leaseId.getBytes(StandardCharsets.UTF_8)).toString());
            settings.vpcEgressConnectorArn().filter(value -> !value.isBlank())
                    .ifPresent(value -> launch.egressNetworkConnectors(List.of(value)));
            settings.logGroupName().filter(value -> !value.isBlank()).ifPresent(value -> launch.logging(
                    Logging.builder().cloudWatch(CloudWatchLogging.builder()
                            .logGroup(value).logStream("docker-lease-" + leaseId).build()).build()));
            var result = microvms.runMicrovm(launch.build());
            transition(leaseId, 0, "CREATING", "RUNNING", Map.of(MICROVM, result.microvmId(), ENDPOINT,
                    result.endpoint() == null ? "" : result.endpoint()));
        } catch (RuntimeException failure) {
            transition(leaseId, 0, "CREATING", "FAILED", Map.of());
            throw failure;
        }
        return view(owned(leaseId, subject));
    }

    public DockerLeaseRuntimeView status(String leaseId, DockerLeaseSubject subject) {
        return view(reconcile(owned(leaseId, subject)));
    }

    public DockerLeaseRuntimeView token(String leaseId, DockerLeaseSubject subject) {
        Map<String, AttributeValue> item = reconcile(owned(leaseId, subject));
        ensureNotExpired(item);
        if (!"RUNNING".equals(value(item, STATE))) throw new IllegalStateException("lease is not running");
        var live = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        if (live.state() != MicrovmState.RUNNING) throw new IllegalStateException("MicroVM is " + live.state());
        var token = microvms.createMicrovmAuthToken(CreateMicrovmAuthTokenRequest.builder()
                .microvmIdentifier(value(item, MICROVM)).expirationInMinutes(60)
                .allowedPorts(PortSpecification.builder().port(8080).build()).build());
        String auth = token.authToken() == null ? null : token.authToken().get("X-aws-proxy-auth");
        if (auth == null || auth.isBlank()) throw new IllegalStateException("MicroVM did not issue an ingress token");
        return new DockerLeaseRuntimeView(leaseId, endpoint(item, live.endpoint()), "RUNNING",
                Instant.parse(value(item, EXPIRES)), auth);
    }

    public DockerLeaseRuntimeView suspend(String leaseId, DockerLeaseSubject subject) {
        Map<String, AttributeValue> item = owned(leaseId, subject);
        ensureNotExpired(item);
        if (!"RUNNING".equals(value(item, STATE))) throw new IllegalStateException("lease is not running");
        transition(leaseId, version(item), "RUNNING", "SUSPENDING", Map.of());
        microvms.suspendMicrovm(SuspendMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        return view(owned(leaseId, subject));
    }

    public DockerLeaseRuntimeView resume(String leaseId, DockerLeaseSubject subject) {
        Map<String, AttributeValue> item = owned(leaseId, subject);
        ensureNotExpired(item);
        if (!"SUSPENDED".equals(value(item, STATE))) throw new IllegalStateException("lease is not suspended");
        DockerLeasePolicy.LeaseAuthorization authorization = policy.authorizeResume(toLease(item, subject), subject);
        if (!authorization.permitted()) throw new SecurityException("Docker lease resume is not permitted");
        transition(leaseId, version(item), "SUSPENDED", "RESUMING", Map.of());
        microvms.resumeMicrovm(ResumeMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        return view(owned(leaseId, subject));
    }

    public DockerLeaseRuntimeView close(String leaseId, DockerLeaseSubject subject) {
        Map<String, AttributeValue> item = owned(leaseId, subject);
        String current = value(item, STATE);
        if ("TERMINATED".equals(current) || "TERMINATING".equals(current)) return view(item);
        transition(leaseId, version(item), current, "TERMINATING", Map.of());
        microvms.terminateMicrovm(TerminateMicrovmRequest.builder().microvmIdentifier(value(item, MICROVM)).build());
        Map<String, AttributeValue> transitioning = owned(leaseId, subject);
        transition(leaseId, version(transitioning), "TERMINATING", "TERMINATED", Map.of());
        return view(owned(leaseId, subject));
    }

    private Map<String, AttributeValue> owned(String leaseId, DockerLeaseSubject subject) {
        Map<String, AttributeValue> item = read(leaseId);
        if (item.isEmpty() || !subject.callerKey().equals(value(item, CALLER))) {
            throw new IllegalArgumentException("Docker lease not found");
        }
        return item;
    }

    private Map<String, AttributeValue> reconcile(Map<String, AttributeValue> item) {
        String microvmId = value(item, MICROVM);
        String state = value(item, STATE);
        if (microvmId.isBlank() || (!"SUSPENDING".equals(state) && !"RESUMING".equals(state))) return item;
        MicrovmState actual = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(microvmId).build()).state();
        String next = "SUSPENDING".equals(state) && actual == MicrovmState.SUSPENDED ? "SUSPENDED"
                : "RESUMING".equals(state) && actual == MicrovmState.RUNNING ? "RUNNING" : null;
        if (next == null) return item;
        transition(value(item, ID), version(item), state, next, Map.of());
        return read(value(item, ID));
    }

    private void transition(String leaseId, long expectedVersion, String expectedState, String nextState,
                            Map<String, String> fields) {
        Map<String, String> names = new LinkedHashMap<>(Map.of("#state", STATE, "#version", VERSION));
        Map<String, AttributeValue> values = new LinkedHashMap<>(Map.of(":expected", text(expectedState),
                ":next", text(nextState), ":version", number(expectedVersion), ":nextVersion", number(expectedVersion + 1)));
        StringBuilder update = new StringBuilder("SET #state = :next, #version = :nextVersion");
        int index = 0;
        for (var entry : fields.entrySet()) {
            String key = "#field" + index; String value = ":field" + index++;
            names.put(key, entry.getKey()); values.put(value, text(entry.getValue()));
            update.append(", ").append(key).append(" = ").append(value);
        }
        dynamo.updateItem(UpdateItemRequest.builder().tableName(settings.sessionsTable()).key(Map.of(ID, text(leaseId)))
                .updateExpression(update.toString()).conditionExpression("#state = :expected AND #version = :version")
                .expressionAttributeNames(names).expressionAttributeValues(values).build());
    }

    private Map<String, AttributeValue> read(String leaseId) {
        Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder().tableName(settings.sessionsTable())
                .consistentRead(true).key(Map.of(ID, text(leaseId))).build()).item();
        return item == null ? Map.of() : item;
    }

    private static cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease toLease(
            Map<String, AttributeValue> item, DockerLeaseSubject subject) {
        return new cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease(value(item, ID), value(item, NAME),
                subject, value(item, ORGANIZATION), value(item, MICROVM), value(item, ENDPOINT),
                cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseState.valueOf(value(item, STATE)),
                Instant.EPOCH, Instant.parse(value(item, EXPIRES)), null, version(item));
    }

    private static DockerLeaseRuntimeView view(Map<String, AttributeValue> item) {
        return new DockerLeaseRuntimeView(value(item, ID), value(item, ENDPOINT), value(item, STATE),
                Instant.parse(value(item, EXPIRES)), null);
    }
    private void ensureNotExpired(Map<String, AttributeValue> item) {
        if (!Instant.parse(value(item, EXPIRES)).isAfter(clock.instant())) throw new IllegalStateException("lease has expired");
    }
    private static long version(Map<String, AttributeValue> item) { return Long.parseLong(value(item, VERSION)); }
    private static String deterministicId(String caller, String name) {
        return UUID.nameUUIDFromBytes((caller + "\u0000" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static AttributeValue text(String value) { return AttributeValue.builder().s(value).build(); }
    private static AttributeValue number(long value) { return AttributeValue.builder().n(Long.toString(value)).build(); }
    private static String value(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name); return value == null ? "" : value.s();
    }
    private static String endpoint(Map<String, AttributeValue> item, String liveEndpoint) {
        return liveEndpoint == null || liveEndpoint.isBlank() ? value(item, ENDPOINT) : liveEndpoint;
    }
}
