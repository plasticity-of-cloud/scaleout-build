/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

/** Persistence for one isolated Docker daemon per client session. */
public interface DockerSessionStore extends AutoCloseable {

    /** A Docker session is addressed by a bearer token plus a random session id. */
    record DockerSession(
            String sessionKey,
            String microvmId,
            String endpoint,
            long idleExpiresAt,
            long expiresAt) {

        public boolean expiredAt(long epochSecond) {
            return idleExpiresAt <= epochSecond || expiresAt <= epochSecond;
        }
    }

    Optional<DockerSession> find(String sessionKey);

    void save(DockerSession session);

    void touch(String sessionKey, long idleExpiresAt);

    List<DockerSession> expired(long epochSecond);

    void delete(String sessionKey);

    @Override
    void close();

    /** Local smoke-test store; deployed gateways use DynamoDB so restarts do not lose sessions. */
    final class InMemory implements DockerSessionStore {
        private final Map<String, DockerSession> sessions = new ConcurrentHashMap<>();

        @Override
        public Optional<DockerSession> find(String sessionKey) {
            DockerSession session = sessions.get(sessionKey);
            if (session != null && session.expiredAt(now())) {
                sessions.remove(sessionKey);
                return Optional.empty();
            }
            return Optional.ofNullable(session);
        }

        @Override
        public void save(DockerSession session) {
            sessions.put(session.sessionKey(), session);
        }

        @Override
        public void touch(String sessionKey, long idleExpiresAt) {
            sessions.computeIfPresent(sessionKey, (key, current) -> new DockerSession(
                    current.sessionKey(), current.microvmId(), current.endpoint(),
                    Math.min(idleExpiresAt, current.expiresAt()), current.expiresAt()));
        }

        @Override
        public List<DockerSession> expired(long epochSecond) {
            List<DockerSession> result = new ArrayList<>();
            for (DockerSession session : sessions.values()) {
                if (session.expiredAt(epochSecond)) {
                    result.add(session);
                }
            }
            return result;
        }

        @Override
        public void delete(String sessionKey) {
            sessions.remove(sessionKey);
        }

        @Override
        public void close() {
            sessions.clear();
        }

        private static long now() {
            return System.currentTimeMillis() / 1000L;
        }
    }

    /** DynamoDB-backed session store. The table is small and its TTL is only a backstop. */
    final class DynamoDb implements DockerSessionStore {
        private static final String PK = "sessionKey";
        private static final String MICROVM_ID = "microvmId";
        private static final String ENDPOINT = "endpoint";
        private static final String IDLE_EXPIRES_AT = "idleExpiresAt";
        private static final String EXPIRES_AT = "expiresAt";
        private static final String TTL = "ttl";

        private final DynamoDbClient dynamoDb;
        private final String tableName;

        public DynamoDb(DynamoDbClient dynamoDb, String tableName) {
            if (dynamoDb == null) {
                throw new IllegalArgumentException("dynamoDb");
            }
            if (tableName == null || tableName.isBlank()) {
                throw new IllegalArgumentException("tableName");
            }
            this.dynamoDb = dynamoDb;
            this.tableName = tableName;
        }

        @Override
        public Optional<DockerSession> find(String sessionKey) {
            Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .consistentRead(true)
                    .key(Map.of(PK, AttributeValue.builder().s(sessionKey).build()))
                    .build()).item();
            if (item == null || item.isEmpty()) {
                return Optional.empty();
            }
            DockerSession session = fromItem(item);
            if (session.expiredAt(System.currentTimeMillis() / 1000L)) {
                return Optional.empty();
            }
            return Optional.of(session);
        }

        @Override
        public void save(DockerSession session) {
            dynamoDb.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(Map.of(
                            PK, s(session.sessionKey()),
                            MICROVM_ID, s(session.microvmId()),
                            ENDPOINT, s(session.endpoint()),
                            IDLE_EXPIRES_AT, n(session.idleExpiresAt()),
                            EXPIRES_AT, n(session.expiresAt()),
                            TTL, n(session.expiresAt() + 86_400L)))
                    .build());
        }

        @Override
        public void touch(String sessionKey, long idleExpiresAt) {
            try {
                dynamoDb.updateItem(UpdateItemRequest.builder()
                        .tableName(tableName)
                        .key(Map.of(PK, AttributeValue.builder().s(sessionKey).build()))
                        .updateExpression("SET #idle = :idle")
                        .conditionExpression("attribute_exists(#pk)")
                        .expressionAttributeNames(Map.of("#idle", IDLE_EXPIRES_AT, "#pk", PK))
                        .expressionAttributeValues(Map.of(
                                ":idle", AttributeValue.builder().n(Long.toString(idleExpiresAt)).build()))
                        .build());
            } catch (ConditionalCheckFailedException ignored) {
                // The reaper removed the session between ensureSession() and touch(). The
                // in-flight request may finish; the next request will create a fresh VM.
            }
        }

        @Override
        public List<DockerSession> expired(long epochSecond) {
            List<DockerSession> sessions = new ArrayList<>();
            for (Map<String, AttributeValue> item : dynamoDb.scanPaginator(
                    ScanRequest.builder().tableName(tableName).build()).items()) {
                DockerSession session = fromItem(item);
                if (session.expiredAt(epochSecond)) {
                    sessions.add(session);
                }
            }
            return sessions;
        }

        @Override
        public void delete(String sessionKey) {
            dynamoDb.deleteItem(DeleteItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(PK, AttributeValue.builder().s(sessionKey).build()))
                    .build());
        }

        @Override
        public void close() {
            // The client is owned by DockerBuildGatewayMain.
        }

        private static DockerSession fromItem(Map<String, AttributeValue> item) {
            return new DockerSession(
                    required(item, PK),
                    required(item, MICROVM_ID),
                    required(item, ENDPOINT),
                    number(item, IDLE_EXPIRES_AT),
                    number(item, EXPIRES_AT));
        }

        private static String required(Map<String, AttributeValue> item, String name) {
            AttributeValue value = item.get(name);
            if (value == null || value.s() == null || value.s().isBlank()) {
                throw new IllegalStateException("Docker session record is missing " + name);
            }
            return value.s();
        }

        private static long number(Map<String, AttributeValue> item, String name) {
            AttributeValue value = item.get(name);
            if (value == null || value.n() == null || value.n().isBlank()) {
                return 0L;
            }
            return Long.parseLong(value.n());
        }

        private static AttributeValue s(String value) {
            return AttributeValue.builder().s(value == null ? "" : value).build();
        }

        private static AttributeValue n(long value) {
            return AttributeValue.builder().n(Long.toString(value)).build();
        }
    }
}