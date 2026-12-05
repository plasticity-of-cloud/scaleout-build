/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.PhaseResult;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

/**
 * Best-effort heartbeat to the runner's DynamoDB run/job record.
 *
 * <p>The heartbeat is enabled only when {@code SCALEOUT_RUNNER_TABLE} (or
 * {@code SCALEOUT_RUNNER_TABLE_NAME}) is set. Failures are logged and never fail the build: the
 * status document in S3 remains the authoritative terminal result.
 */
public final class Heartbeat implements AutoCloseable {

    private static final long INTERVAL_SECONDS = 15;

    private final DynamoDbClient client;
    private final String table;
    private final String runId;
    private final String jobId;
    private final ScheduledExecutorService scheduler;
    private final Map<String, String> phaseStates = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile String state = "STARTING";
    private volatile String terminalState;
    private volatile String failureReason;
    private volatile String lastError;

    private Heartbeat(DynamoDbClient client, String table, String runId, String jobId) {
        this.client = client;
        this.table = table;
        this.runId = runId;
        this.jobId = jobId;
        if (client != null) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "scaleout-runner-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
            this.scheduler.scheduleWithFixedDelay(this::writeQuietly, INTERVAL_SECONDS,
                    INTERVAL_SECONDS, TimeUnit.SECONDS);
        } else {
            this.scheduler = null;
        }
    }

    /** Starts a heartbeat when a table is configured; otherwise returns a disabled no-op. */
    public static Heartbeat startIfConfigured(String runId, String jobId) {
        return startIfConfigured(runId, jobId, null);
    }

    /**
     * Starts a heartbeat using an explicit table (for example the MicroVM hook payload's
     * {@code tableName}) or, when blank, the environment configuration.
     */
    public static Heartbeat startIfConfigured(String runId, String jobId, String tableOverride) {
        String table = tableOverride;
        if (table == null || table.isBlank()) {
            table = System.getenv("SCALEOUT_RUNNER_TABLE");
        }
        if (table == null || table.isBlank()) {
            table = System.getenv("SCALEOUT_RUNNER_TABLE_NAME");
        }
        if (table == null || table.isBlank()) {
            return new Heartbeat(null, null, runId, jobId);
        }
        try {
            DynamoDbClient client = DynamoDbClient.builder()
                    .httpClientBuilder(UrlConnectionHttpClient.builder())
                    .build();
            return new Heartbeat(client, table, runId, jobId);
        } catch (RuntimeException e) {
            WorkerLog.warn("DynamoDB heartbeat is disabled: " + e.getMessage());
            return new Heartbeat(null, null, runId, jobId);
        }
    }

    public void updateState(String newState) {
        this.state = newState;
        writeQuietly();
    }

    public void updatePhases(List<PhaseResult> phases) {
        for (PhaseResult phase : phases) {
            phaseStates.put(phase.name(), phase.status());
        }
    }

    public void terminal(JobStatus status) {
        // Keep the top-level state non-terminal so the reaper still scans this record and can
        // reconcile the authoritative status.json. A terminal worker state is written to a
        // separate attribute; the control plane owns the lifecycle transition.
        this.terminalState = status.status();
        this.failureReason = status.failureReason();
        if (status.phases() != null) {
            updatePhases(status.phases());
        }
        writeQuietly();
        close();
    }

    private void writeQuietly() {
        if (client == null || closed.get()) {
            return;
        }
        synchronized (this) {
            if (client == null || closed.get()) {
                return;
            }
            try {
                writeHeartbeat();
                if (lastError != null) {
                    WorkerLog.info("DynamoDB heartbeat recovered");
                    lastError = null;
                }
            } catch (ConditionalCheckFailedException e) {
                // The control plane creates the record before launching the backend; if it is not
                // there yet, skip this tick rather than creating a partial record.
            } catch (RuntimeException e) {
                String message = e.getMessage();
                String key = message == null ? "<null>" : message;
                if (!key.equals(lastError)) {
                    WorkerLog.warn("DynamoDB heartbeat failed: " + message);
                    lastError = key;
                }
            }
        }
    }

    private void writeHeartbeat() {
        String now = Instant.now().toString();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, AttributeValue> values = new LinkedHashMap<>();
        StringBuilder update = new StringBuilder(
                "SET #updatedAt = :updatedAt, #lastHeartbeatAt = :lastHeartbeatAt, "
                        + "#state = :state");
        names.put("#updatedAt", "updatedAt");
        names.put("#lastHeartbeatAt", "lastHeartbeatAt");
        names.put("#state", "state");
        values.put(":updatedAt", AttributeValue.fromS(now));
        values.put(":lastHeartbeatAt", AttributeValue.fromS(now));
        values.put(":state", AttributeValue.fromS(state));

        if (!phaseStates.isEmpty()) {
            update.append(", #phaseStates = :phaseStates");
            names.put("#phaseStates", "phaseStates");
            Map<String, AttributeValue> phaseValues = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : phaseStates.entrySet()) {
                phaseValues.put(entry.getKey(), AttributeValue.fromS(entry.getValue()));
            }
            values.put(":phaseStates", AttributeValue.fromM(phaseValues));
        }
        if (failureReason != null) {
            update.append(", #failureReason = :failureReason");
            names.put("#failureReason", "failureReason");
            values.put(":failureReason", AttributeValue.fromS(failureReason));
        }
        if (terminalState != null) {
            update.append(", #workerState = :workerState");
            names.put("#workerState", "workerState");
            values.put(":workerState", AttributeValue.fromS(terminalState));
        }

        client.updateItem(UpdateItemRequest.builder()
                .tableName(table)
                .key(Map.of(
                        "runId", AttributeValue.fromS(runId),
                        "jobId", AttributeValue.fromS(jobId)))
                .updateExpression(update.toString())
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .conditionExpression("attribute_exists(runId)")
                .build());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (client != null) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // Teardown.
            }
        }
    }
}