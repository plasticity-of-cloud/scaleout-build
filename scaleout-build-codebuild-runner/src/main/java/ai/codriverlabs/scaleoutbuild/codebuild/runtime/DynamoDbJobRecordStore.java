/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

/**
 * DynamoDB persistence for {@link JobRecord}.
 *
 * <p>The table uses {@code runId} as partition key and {@code jobId} as sort key. The complete
 * record is stored as one JSON document so the control plane can evolve the record without a
 * schema migration. The small set of attributes needed by lifecycle operations is duplicated as
 * top-level attributes for scans and operator inspection.
 *
 * <p>The JSON document contains only {@link JobRecord} fields. It never contains the execution
 * plan or its environment, which is what keeps plaintext parameter-store and secrets-manager
 * references and any secret-looking buildspec values out of the run record.
 */
public final class DynamoDbJobRecordStore implements JobRecordStore {

    private static final Logger LOG = LoggerFactory.getLogger(DynamoDbJobRecordStore.class);

    public static final String RUN_ID = "runId";
    public static final String JOB_ID = "jobId";
    public static final String DOCUMENT = "document";
    public static final String LEGACY_DOCUMENT = "record";
    public static final String STATE = "state";
    public static final String EXPIRES_AT = "expiresAt";
    public static final String LAST_HEARTBEAT_AT = "lastHeartbeatAt";
    public static final String UPDATED_AT = "updatedAt";
    public static final String BACKEND = "backend";
    public static final String FAILURE_REASON = "failureReason";
    public static final String PHASE_STATES = "phaseStates";
    public static final String TTL = "ttl";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final ObjectMapper mapper;
    private final Clock clock;

    public DynamoDbJobRecordStore(DynamoDbClient dynamoDb, String tableName) {
        this(dynamoDb, tableName, Json.jsonMapper(), Clock.systemUTC());
    }

    public DynamoDbJobRecordStore(DynamoDbClient dynamoDb, String tableName, ObjectMapper mapper) {
        this(dynamoDb, tableName, mapper, Clock.systemUTC());
    }

    public DynamoDbJobRecordStore(DynamoDbClient dynamoDb, String tableName,
                                  ObjectMapper mapper, Clock clock) {
        if (dynamoDb == null) {
            throw new IllegalArgumentException("dynamoDb");
        }
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName");
        }
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.mapper = mapper == null ? Json.jsonMapper() : mapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Override
    public Optional<JobRecord> load(String runId, String jobId) {
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                        .tableName(tableName)
                        .consistentRead(true)
                        .key(key(runId, jobId))
                        .build())
                .item();
        if (item == null || item.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(fromItem(item));
    }

    @Override
    public void save(JobRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("record");
        }
        String json;
        try {
            json = mapper.writeValueAsString(record);
        } catch (Exception e) {
            throw new RunnerJobException("Failed to serialize job record "
                    + record.runId() + "/" + record.jobId(), e);
        }

        Map<String, AttributeValue> item = new LinkedHashMap<>();
        item.put(RUN_ID, string(record.runId()));
        item.put(JOB_ID, string(record.jobId()));
        item.put(DOCUMENT, string(json));
        item.put(STATE, string(state(record)));
        if (hasText(record.expiresAt())) {
            item.put(EXPIRES_AT, string(record.expiresAt()));
        }
        if (hasText(record.lastHeartbeatAt())) {
            item.put(LAST_HEARTBEAT_AT, string(record.lastHeartbeatAt()));
        }
        if (hasText(record.updatedAt())) {
            item.put(UPDATED_AT, string(record.updatedAt()));
        }
        if (hasText(record.backend())) {
            item.put(BACKEND, string(record.backend()));
        }
        if (hasText(record.failureReason())) {
            item.put(FAILURE_REASON, string(record.failureReason()));
        }
        if (record.phaseStates() != null && !record.phaseStates().isEmpty()) {
            Map<String, AttributeValue> phases = new LinkedHashMap<>();
            record.phaseStates().forEach((name, state) ->
                    phases.put(name, string(state)));
            item.put(PHASE_STATES, AttributeValue.builder().m(phases).build());
        }
        if (isTerminal(record)) {
            long ttl = Instant.now(clock)
                    .plusSeconds(RuntimeConfig.TERMINAL_RECORD_TTL_DAYS * 24 * 60 * 60)
                    .getEpochSecond();
            item.put(TTL, AttributeValue.builder().n(Long.toString(ttl)).build());
        }

        dynamoDb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(item)
                .build());
    }

    @Override
    public List<JobRecord> scanNonTerminal() {
        Map<String, AttributeValue> values = new LinkedHashMap<>();
        values.put(":succeeded", string(RunState.SUCCEEDED.name()));
        values.put(":failed", string(RunState.FAILED.name()));
        values.put(":cancelled", string(RunState.CANCELLED.name()));
        values.put(":expired", string(RunState.EXPIRED.name()));
        values.put(":succeeded_lower", string("succeeded"));
        values.put(":failed_lower", string("failed"));
        values.put(":cancelled_lower", string("cancelled"));
        values.put(":expired_lower", string("expired"));

        List<JobRecord> records = new ArrayList<>();
        Map<String, AttributeValue> exclusiveStartKey = null;
        do {
            ScanRequest.Builder request = ScanRequest.builder()
                    .tableName(tableName)
                    .filterExpression("attribute_exists(runId) AND "
                            + "(attribute_not_exists(#state) OR NOT #state IN "
                            + "(:succeeded, :failed, :cancelled, :expired, "
                            + ":succeeded_lower, :failed_lower, :cancelled_lower, "
                            + ":expired_lower))")
                    .expressionAttributeNames(Map.of("#state", STATE))
                    .expressionAttributeValues(values);
            if (exclusiveStartKey != null && !exclusiveStartKey.isEmpty()) {
                request.exclusiveStartKey(exclusiveStartKey);
            }
            ScanResponse response = dynamoDb.scan(request.build());
            for (Map<String, AttributeValue> item : response.items()) {
                try {
                    records.add(fromItem(item));
                } catch (RuntimeException e) {
                    LOG.warn("Skipping unreadable job record {} / {}: {}",
                            value(item.get(RUN_ID)), value(item.get(JOB_ID)), e.getMessage());
                }
            }
            exclusiveStartKey = response.lastEvaluatedKey();
        } while (exclusiveStartKey != null && !exclusiveStartKey.isEmpty());
        return records;
    }

    private JobRecord fromItem(Map<String, AttributeValue> item) {
        String json = value(item.get(DOCUMENT));
        if (!hasText(json)) {
            json = value(item.get(LEGACY_DOCUMENT));
        }
        if (!hasText(json)) {
            throw new RunnerJobException("Job record item has no JSON document");
        }
        try {
            JobRecord stored = mapper.readValue(json, JobRecord.class);
            // The worker sends best-effort heartbeats with UpdateItem, which updates the
            // top-level lifecycle attributes but cannot rewrite our JSON document. Merge those
            // attributes on every read so heartbeat, worker phase states, and terminal worker
            // state are visible to status polling and the reaper.
            RunState documentState = JobRecords.parseState(stored.state());
            boolean documentTerminal = documentState != null && documentState.terminal();

            String state = documentTerminal
                    ? stored.state()
                    : firstNonBlank(value(item.get(STATE)), stored.state());
            String updatedAt = firstNonBlank(value(item.get(UPDATED_AT)), stored.updatedAt());
            String lastHeartbeatAt = firstNonBlank(value(item.get(LAST_HEARTBEAT_AT)),
                    stored.lastHeartbeatAt());
            String expiresAt = firstNonBlank(value(item.get(EXPIRES_AT)), stored.expiresAt());
            String failureReason = documentTerminal
                    ? stored.failureReason()
                    : firstNonBlank(value(item.get(FAILURE_REASON)), stored.failureReason());
            Map<String, String> phaseStates = documentTerminal
                    ? stored.phaseStates()
                    : firstNonEmpty(phaseStateAttribute(item.get(PHASE_STATES)),
                            stored.phaseStates());

            return new JobRecord(
                    firstNonBlank(stored.runId(), value(item.get(RUN_ID))),
                    firstNonBlank(stored.jobId(), value(item.get(JOB_ID))),
                    stored.projectName(), stored.backend(), state, stored.planBucket(),
                    stored.planKey(), stored.backendHandle(), stored.logGroupName(),
                    stored.logStreamName(), stored.artifactPrefix(), stored.reportPrefix(),
                    failureReason, stored.createdAt(), updatedAt, lastHeartbeatAt, expiresAt,
                    phaseStates);
        } catch (Exception e) {
            throw new RunnerJobException("Failed to deserialize job record document", e);
        }
    }

    private static Map<String, String> phaseStateAttribute(AttributeValue value) {
        if (value == null || value.m() == null || value.m().isEmpty()) {
            return Map.of();
        }
        Map<String, String> phases = new LinkedHashMap<>();
        value.m().forEach((name, phase) -> {
            if (phase.s() != null) {
                phases.put(name, phase.s());
            }
        });
        return Map.copyOf(phases);
    }

    private static String firstNonBlank(String first, String second) {
        return hasText(first) ? first : second;
    }

    private static Map<String, String> firstNonEmpty(Map<String, String> first,
                                                     Map<String, String> second) {
        return first != null && !first.isEmpty() ? first : second;
    }

    private static Map<String, AttributeValue> key(String runId, String jobId) {
        if (!hasText(runId) || !hasText(jobId)) {
            throw new IllegalArgumentException("runId and jobId are required");
        }
        Map<String, AttributeValue> key = new LinkedHashMap<>();
        key.put(RUN_ID, string(runId));
        key.put(JOB_ID, string(jobId));
        return key;
    }

    private static String state(JobRecord record) {
        return hasText(record.state()) ? record.state() : RunState.STARTING.name();
    }

    private static boolean isTerminal(JobRecord record) {
        RunState state = JobRecords.parseState(record.state());
        return state != null && state.terminal();
    }

    private static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static String value(AttributeValue value) {
        return value == null ? null : value.s();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}