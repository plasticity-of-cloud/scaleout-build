// Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseState;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

/** Community DynamoDB implementation of {@link DockerLeaseStore}. */
public final class DynamoDbDockerLeaseStore implements DockerLeaseStore {
    private static final String ID = "leaseId";
    private static final String CALLER = "callerKey";
    private static final String ROLE = "roleArn";
    private static final String ACCOUNT = "accountId";
    private static final String ORGANIZATION = "organizationId";
    private static final String NAME = "leaseName";
    private static final String MICROVM = "microvmId";
    private static final String ENDPOINT = "endpoint";
    private static final String STATE = "state";
    private static final String CREATED = "createdAt";
    private static final String EXPIRES = "expiresAt";
    private static final String SUSPENDED_UNTIL = "suspendedUntil";
    private static final String VERSION = "version";
    private static final String TTL = "ttl";

    private final DynamoDbClient dynamo;
    private final String tableName;

    public DynamoDbDockerLeaseStore(DynamoDbClient dynamo, String tableName) {
        this.dynamo = java.util.Objects.requireNonNull(dynamo, "dynamo");
        this.tableName = require(tableName, "tableName");
    }

    @Override
    public Optional<DockerLease> get(String leaseId) {
        Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder().tableName(tableName)
                .consistentRead(true).key(Map.of(ID, text(leaseId))).build()).item();
        return item == null || item.isEmpty() ? Optional.empty() : Optional.of(fromItem(item));
    }

    @Override
    public boolean create(DockerLease lease) {
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(tableName).item(toItem(lease))
                    .conditionExpression("attribute_not_exists(#id)")
                    .expressionAttributeNames(Map.of("#id", ID)).build());
            return true;
        } catch (ConditionalCheckFailedException duplicate) {
            return false;
        }
    }

    @Override
    public void replace(DockerLease expected, DockerLease updated) {
        if (!expected.leaseId().equals(updated.leaseId()) || updated.version() != expected.version() + 1) {
            throw new IllegalArgumentException("updated lease must retain its ID and increment its version once");
        }
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(tableName).item(toItem(updated))
                    .conditionExpression("#state = :expectedState AND #version = :expectedVersion")
                    .expressionAttributeNames(Map.of("#state", STATE, "#version", VERSION))
                    .expressionAttributeValues(Map.of(":expectedState", text(expected.state().name()),
                            ":expectedVersion", number(expected.version()))).build());
        } catch (ConditionalCheckFailedException stale) {
            throw new ConcurrentDockerLeaseTransitionException(expected.leaseId());
        }
    }

    private static Map<String, AttributeValue> toItem(DockerLease lease) {
        Map<String, AttributeValue> item = new LinkedHashMap<>();
        item.put(ID, text(lease.leaseId()));
        item.put(CALLER, text(lease.subject().callerKey()));
        item.put(ROLE, text(lease.subject().roleArn()));
        item.put(ACCOUNT, text(lease.subject().accountId()));
        item.put(ORGANIZATION, text(lease.organizationId()));
        item.put(NAME, text(lease.leaseName()));
        optional(item, MICROVM, lease.microvmId());
        optional(item, ENDPOINT, lease.endpoint());
        item.put(STATE, text(lease.state().name()));
        item.put(CREATED, text(lease.createdAt().toString()));
        item.put(EXPIRES, text(lease.expiresAt().toString()));
        if (lease.suspendedUntil() != null) item.put(SUSPENDED_UNTIL, text(lease.suspendedUntil().toString()));
        item.put(VERSION, number(lease.version()));
        item.put(TTL, number(lease.expiresAt().plusSeconds(86400).getEpochSecond()));
        return item;
    }

    private static DockerLease fromItem(Map<String, AttributeValue> item) {
        return new DockerLease(required(item, ID), required(item, NAME),
                new DockerLeaseSubject(required(item, CALLER), required(item, ROLE), required(item, ACCOUNT)),
                required(item, ORGANIZATION), nullable(item, MICROVM), nullable(item, ENDPOINT),
                DockerLeaseState.valueOf(required(item, STATE)), Instant.parse(required(item, CREATED)),
                Instant.parse(required(item, EXPIRES)), optionalInstant(item, SUSPENDED_UNTIL),
                Long.parseLong(required(item, VERSION)));
    }

    private static void optional(Map<String, AttributeValue> item, String name, String value) {
        if (value != null && !value.isBlank()) item.put(name, text(value));
    }
    private static Instant optionalInstant(Map<String, AttributeValue> item, String name) {
        String value = nullable(item, name);
        return value == null ? null : Instant.parse(value);
    }
    private static String required(Map<String, AttributeValue> item, String name) {
        String value = nullable(item, name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Docker lease record is missing " + name);
        return value;
    }
    private static String nullable(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null || value.s() == null || value.s().isBlank() ? null : value.s();
    }
    private static String require(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }
    private static AttributeValue text(String value) { return AttributeValue.builder().s(value).build(); }
    private static AttributeValue number(long value) { return AttributeValue.builder().n(Long.toString(value)).build(); }
}
