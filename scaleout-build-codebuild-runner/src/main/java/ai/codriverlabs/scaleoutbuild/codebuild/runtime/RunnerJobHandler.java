/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.Backend;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Lambda entry point for job lifecycle operations.
 *
 * <p>Actions are deliberately small and are suitable for direct invocation by Step Functions:
 * {@code start}, {@code status}, {@code cancel}, and {@code reap}. An EventBridge scheduled event
 * with no action is treated as {@code reap}.
 *
 * <p>Only the plan's S3 location and run identity are passed between the state machine and this
 * handler. The execution plan is loaded here, used to select a backend, and never copied into the
 * DynamoDB record. Worker secret references stay in the plan; secret values never pass through
 * this class.
 */
public final class RunnerJobHandler
        implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    private static final Logger LOG = LoggerFactory.getLogger(RunnerJobHandler.class);

    private final RuntimeConfig suppliedConfig;
    private final JobRecordStore suppliedStore;
    private final S3Client suppliedS3;
    private final JobBackend suppliedFargate;
    private final JobBackend suppliedMicrovm;
    private final Clock clock;
    private final ObjectMapper mapper;

    private volatile RuntimeConfig config;
    private volatile JobRecordStore store;
    private volatile S3Client s3;
    private volatile DynamoDbClient dynamoDb;
    private volatile EcsClient ecs;
    private volatile LambdaMicrovmsClient microvms;
    private volatile JobBackend fargate;
    private volatile JobBackend microvm;

    /** Lambda entry point; AWS clients are created lazily and reused across invocations. */
    public RunnerJobHandler() {
        this(null, null, null, null, null, Clock.systemUTC());
    }

    public RunnerJobHandler(RuntimeConfig config) {
        this(config, null, null, null, null, Clock.systemUTC());
    }

    /** Injection-friendly constructor for the control-plane collaborators. */
    public RunnerJobHandler(RuntimeConfig config, JobRecordStore store, S3Client s3,
                            JobBackend fargate, JobBackend microvm) {
        this(config, store, s3, fargate, microvm, Clock.systemUTC());
    }

    /** Injection-friendly constructor when AWS SDK clients are already available. */
    public RunnerJobHandler(RuntimeConfig config, DynamoDbClient dynamoDb, S3Client s3,
                            EcsClient ecs, LambdaMicrovmsClient microvms) {
        this(config, null, s3, null, null, Clock.systemUTC());
        this.dynamoDb = dynamoDb;
        this.ecs = ecs;
        this.microvms = microvms;
    }

    RunnerJobHandler(RuntimeConfig config, JobRecordStore store, S3Client s3,
                     JobBackend fargate, JobBackend microvm, Clock clock) {
        this.suppliedConfig = config;
        this.suppliedStore = store;
        this.suppliedS3 = s3;
        this.suppliedFargate = fargate;
        this.suppliedMicrovm = microvm;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.mapper = Json.jsonMapper();
        this.config = config;
        this.store = store;
        this.s3 = s3;
        this.fargate = fargate;
        this.microvm = microvm;
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> input, Context context) {
        Map<String, Object> request = input == null ? Map.of() : input;
        String action = action(request);
        return switch (action) {
            case "start" -> start(request);
            case "status" -> status(request);
            case "cancel" -> cancel(request);
            case "reap" -> reap();
            default -> throw new RunnerJobException("Unsupported action '" + action
                    + "'. Expected start, status, cancel, or reap.");
        };
    }

    private Map<String, Object> start(Map<String, Object> request) {
        String runId = required(first(request, "runId", "runID", "run_id"), "runId");
        String jobId = optional(first(request, "jobId", "jobID", "job_id"), "main");
        PlanLocation location = planLocation(request, runId);

        ExecutionPlan plan = loadPlan(location.bucket(), location.key());
        if (hasText(plan.runId()) && !plan.runId().equals(runId)) {
            throw new RunnerJobException("Plan runId " + plan.runId()
                    + " does not match requested runId " + runId);
        }
        if (hasText(plan.jobId()) && !plan.jobId().equals(jobId)) {
            throw new RunnerJobException("Plan jobId " + plan.jobId()
                    + " does not match requested jobId " + jobId);
        }
        Backend backend = plan.backend();
        if (backend == null) {
            throw new RunnerJobException("Execution plan has no backend");
        }

        Instant now = Instant.now(clock);
        String nowText = now.toString();
        String expiresAt = now.plus(timeoutFor(plan)).toString();
        String logGroup = logGroup(plan);
        String statusBucket = config().statusBucketOr(location.bucket());

        Optional<JobRecord> existing = store().load(runId, jobId);
        if (existing.isPresent() && JobRecords.terminal(existing.get())) {
            return response("start", existing.get(), true);
        }
        if (existing.isPresent() && hasText(existing.get().backendHandle())) {
            // A repeated StartExecution must not create a second task/MicroVM. Refresh the
            // control-plane heartbeat while preserving the backend handle and current state.
            JobRecord current = JobRecords.observed(existing.get(),
                    existing.get().state(), nowText);
            store().save(current);
            return response("start", current, true);
        }

        JobRecord starting = startingRecord(existing.orElse(null), runId, jobId, plan,
                backend, location.bucket(), location.key(), logGroup, nowText, expiresAt);
        // Persist before launch. A crash between the write and the launch leaves a STARTING
        // record that the reaper can expire instead of an untracked backend resource.
        store().save(starting);

        JobBackend.LaunchResult launched;
        try {
            JobBackend backendImplementation = backend(backend);
            launched = backendImplementation.launch(
                    new JobBackend.LaunchRequest(runId, jobId, location.bucket(),
                            location.key(), statusBucket, logGroup, plan));
        } catch (RuntimeException e) {
            String reason = "Backend launch failed: " + safeMessage(e);
            LOG.warn("Failed to start {}/{}: {}", runId, jobId, e.getMessage());
            try {
                store().save(JobRecords.failed(starting, Instant.now(clock).toString(),
                        reason));
            } catch (RuntimeException saveFailure) {
                LOG.warn("Could not persist launch failure for {}/{}: {}",
                        runId, jobId, saveFailure.getMessage());
            }
            throw e;
        }

        JobRecord running = JobRecords.launched(starting, RunState.RUNNING.name(),
                launched.backendHandle(),
                firstNonBlank(launched.logGroupName(), logGroup),
                launched.logStreamName(), nowText, expiresAt);
        try {
            store().save(running);
        } catch (RuntimeException firstSaveFailure) {
            // The compute exists now. Do not mark the job FAILED (and therefore invisible to
            // the reaper) merely because the handle write failed. Retry once for a transient
            // DynamoDB error; otherwise leave the STARTING record non-terminal so the
            // Step Functions retry/reaper can recover it.
            LOG.warn("Failed to persist RUNNING state for {}/{}: {}",
                    runId, jobId, firstSaveFailure.getMessage());
            try {
                store().save(running);
            } catch (RuntimeException secondSaveFailure) {
                LOG.error("Backend {} launched for {}/{} but its handle could not be persisted: {}",
                        launched.backendHandle(), runId, jobId,
                        secondSaveFailure.getMessage());
                throw firstSaveFailure;
            }
        }
        Map<String, Object> response = response("start", running, false);
        if (hasText(launched.endpoint())) {
            response.put("endpoint", launched.endpoint());
        }
        return response;
    }

    private Map<String, Object> status(Map<String, Object> request) {
        String runId = required(first(request, "runId", "runID", "run_id"), "runId");
        String jobId = optional(first(request, "jobId", "jobID", "job_id"), "main");
        Optional<JobRecord> stored = store().load(runId, jobId);
        if (stored.isEmpty()) {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("action", "status");
            response.put("runId", runId);
            response.put("jobId", jobId);
            response.put("state", "NOT_FOUND");
            response.put("status", RunState.FAILED.name());
            response.put("terminal", true);
            response.put("found", false);
            response.put("failureReason", "No job record exists for " + runId + "/" + jobId);
            return response;
        }

        JobRecord record = stored.get();
        String now = Instant.now(clock).toString();
        Optional<JobStatus> status;
        try {
            status = statusReader().read(record);
        } catch (RuntimeException e) {
            if (JobRecords.terminal(record)) {
                Map<String, Object> response = response("status", record, true);
                response.put("statusReadError", safeMessage(e));
                return response;
            }
            throw e;
        }
        if (status.isPresent()) {
            JobStatus workerStatus = status.get();
            RunState state = workerState(workerStatus);
            Map<String, String> phases = JobRecords.phaseStates(workerStatus);
            if (state.terminal()) {
                String reason = workerStatus.failureReason();
                if (reason == null && state == RunState.FAILED) {
                    reason = "Worker reported failure (exitCode="
                            + workerStatus.exitCode() + ")";
                }
                JobRecord terminal = JobRecords.terminal(record, state, now, reason, phases);
                store().save(terminal);
                Map<String, Object> response = response("status", terminal, false);
                response.put("jobStatus", mapper.convertValue(workerStatus, Map.class));
                response.put("exitCode", workerStatus.exitCode());
                return response;
            }
            if (JobRecords.terminal(record)) {
                return response("status", record, true);
            }
            JobRecord observed = JobRecords.observed(record, observedState(record, state.name()),
                    now, workerStatus.failureReason(), phases);
            store().save(observed);
            Map<String, Object> response = response("status", observed, false);
            response.put("jobStatus", mapper.convertValue(workerStatus, Map.class));
            return response;
        }

        if (JobRecords.terminal(record)) {
            return response("status", record, true);
        }

        if (!hasText(record.backendHandle())) {
            Optional<String> discovered = backendFor(record).discoverHandle(record);
            if (discovered.isPresent()) {
                record = JobRecords.withBackendHandle(record, discovered.get(), now);
                store().save(record);
            }
        }
        if (!hasText(record.backendHandle())) {
            JobRecord observed = JobRecords.observed(record,
                    observedState(record, RunState.STARTING.name()), now);
            store().save(observed);
            return response("status", observed, false);
        }

        JobBackend.PollResult poll = backendFor(record).poll(record);
        if (poll.terminal()) {
            String reason = poll.reason();
            if (reason == null && poll.state() == RunState.FAILED) {
                reason = "Backend reported " + poll.backendState();
            }
            JobRecord terminal = JobRecords.terminal(record, terminalStateFor(record, poll.state()),
                    now, reason,
                    record.phaseStates());
            store().save(terminal);
            Map<String, Object> response = response("status", terminal, false);
            response.put("backendState", poll.backendState());
            if (poll.exitCode() != null) {
                response.put("exitCode", poll.exitCode());
            }
            return response;
        }

        JobRecord observed = JobRecords.observed(record,
                observedState(record, poll.state().name()), now);
        store().save(observed);
        Map<String, Object> response = response("status", observed, false);
        response.put("backendState", poll.backendState());
        if (poll.exitCode() != null) {
            response.put("exitCode", poll.exitCode());
        }
        return response;
    }

    private Map<String, Object> cancel(Map<String, Object> request) {
        String runId = required(first(request, "runId", "runID", "run_id"), "runId");
        String jobId = optional(first(request, "jobId", "jobID", "job_id"), "main");
        Optional<JobRecord> stored = store().load(runId, jobId);
        if (stored.isEmpty()) {
            // Cancellation is idempotent. A repeated cancel after TTL, or a cancel for a job
            // whose start never created a record, has no backend work left to stop.
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("action", "cancel");
            response.put("runId", runId);
            response.put("jobId", jobId);
            response.put("state", RunState.CANCELLED.name());
            response.put("status", RunState.CANCELLED.name());
            response.put("terminal", true);
            response.put("found", false);
            response.put("idempotent", true);
            return response;
        }

        JobRecord record = stored.get();
        if (JobRecords.terminal(record)) {
            Map<String, Object> response = response("cancel", record, true);
            response.put("idempotent", true);
            return response;
        }

        // If the worker completed between the caller's status check and this cancel, its terminal
        // result wins over the cancellation race.
        Optional<JobStatus> workerStatus = Optional.empty();
        try {
            workerStatus = statusReader().read(record);
        } catch (RuntimeException e) {
            LOG.warn("Could not read worker status while cancelling {}/{}: {}",
                    runId, jobId, e.getMessage());
        }
        if (workerStatus.isPresent()) {
            RunState state = workerState(workerStatus.get());
            if (state.terminal()) {
                JobRecord terminal = JobRecords.terminal(record, state,
                        Instant.now(clock).toString(), workerStatus.get().failureReason(),
                        JobRecords.phaseStates(workerStatus.get()));
                store().save(terminal);
                return response("cancel", terminal, true);
            }
        }

        if (!hasText(record.backendHandle())) {
            Optional<String> discovered = backendFor(record).discoverHandle(record);
            if (discovered.isPresent()) {
                record = JobRecords.withBackendHandle(record, discovered.get(),
                        Instant.now(clock).toString());
                store().save(record);
            }
        }
        if (hasText(record.backendHandle())) {
            backendFor(record).stop(record, "Cancelled by runner");
        }
        String reason = "Cancellation requested by runner";
        JobRecord cancelling = new JobRecord(record.runId(), record.jobId(),
                record.projectName(), record.backend(), RunState.CANCELLING.name(),
                record.planBucket(), record.planKey(), record.backendHandle(),
                record.logGroupName(), record.logStreamName(), record.artifactPrefix(),
                record.reportPrefix(), reason, record.createdAt(),
                Instant.now(clock).toString(), record.lastHeartbeatAt(), record.expiresAt(),
                record.phaseStates());
        store().save(cancelling);
        Map<String, Object> response = response("cancel", cancelling, false);
        response.put("idempotent", true);
        return response;
    }

    private Map<String, Object> reap() {
        JobReaper reaper = new JobReaper(store(), this::fargate, this::microvm,
                statusReader(), config(), clock);
        JobReaper.ReapResult result = reaper.reap();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("action", "reap");
        response.put("scanned", result.scanned());
        response.put("expired", result.expired());
        response.put("settled", result.settled());
        response.put("running", result.running());
        response.put("expiredJobs", result.expiredJobs());
        response.put("errors", result.errors());
        return response;
    }

    private ExecutionPlan loadPlan(String bucket, String key) {
        try {
            byte[] json = s3().getObjectAsBytes(GetObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .build())
                    .asByteArray();
            return mapper.readValue(json, ExecutionPlan.class);
        } catch (NoSuchKeyException e) {
            throw new RunnerJobException("Execution plan not found at s3://" + bucket + "/"
                    + key, e);
        } catch (S3Exception e) {
            throw new RunnerJobException("Failed to read execution plan s3://" + bucket + "/"
                    + key + ": " + e.getMessage(), e);
        } catch (Exception e) {
            throw new RunnerJobException("Failed to deserialize execution plan s3://" + bucket
                    + "/" + key + ": " + e.getMessage(), e);
        }
    }

    private PlanLocation planLocation(Map<String, Object> request, String runId) {
        String bucket = first(request, "planBucket", "plan_bucket");
        String key = first(request, "planKey", "plan_key");
        String uri = first(request, "planS3Uri", "planUri", "plan_location", "planLocation");

        Object plan = value(request, "plan");
        if (plan instanceof Map<?, ?> planMap) {
            if (!hasText(bucket)) {
                bucket = first(planMap, "bucket", "planBucket");
            }
            if (!hasText(key)) {
                key = first(planMap, "key", "planKey");
            }
            if (!hasText(uri)) {
                uri = first(planMap, "uri", "s3Uri", "planUri", "planS3Uri");
            }
        } else if (plan instanceof String planValue && hasText(planValue)) {
            uri = planValue;
        }

        if (hasText(uri)) {
            S3Location parsed = S3Location.parse(uri);
            if (!hasText(bucket)) {
                bucket = parsed.bucket();
            }
            if (!hasText(key)) {
                key = parsed.key();
            }
        }
        if (!hasText(key)) {
            key = RunnerPaths.planKey(runId);
        }
        if (!hasText(bucket)) {
            bucket = config().requireBucket();
        }
        return new PlanLocation(bucket, key);
    }

    private JobRecord startingRecord(JobRecord existing, String runId, String jobId,
                                     ExecutionPlan plan, Backend backend, String planBucket,
                                     String planKey, String logGroup, String now,
                                     String expiresAt) {
        String createdAt = existing != null && hasText(existing.createdAt())
                ? existing.createdAt() : now;
        return new JobRecord(runId, jobId, plan.projectName(), backend.name(),
                RunState.STARTING.name(), planBucket, planKey, null, logGroup, null,
                RunnerPaths.artifactPrefix(plan.storagePrefix(), runId),
                RunnerPaths.reportPrefix(plan.storagePrefix(), runId),
                null, createdAt, now, now, expiresAt, Map.of());
    }

    private Duration timeoutFor(ExecutionPlan plan) {
        int timeout = plan.timeoutMinutes() > 0
                ? plan.timeoutMinutes() : config().defaultTimeoutMinutes();
        return Duration.ofMinutes(timeout).plus(config().cleanupGrace());
    }

    private String logGroup(ExecutionPlan plan) {
        if (hasText(config().logGroupName())) {
            return config().logGroupName();
        }
        return plan.logGroupName();
    }

    private JobBackend backend(Backend backend) {
        return switch (backend) {
            case FARGATE -> fargate();
            case MICROVM -> microvm();
        };
    }

    private JobBackend backendFor(JobRecord record) {
        String value = record.backend();
        if (hasText(value)) {
            if (value.equalsIgnoreCase(Backend.FARGATE.name())
                    || value.equalsIgnoreCase(Backend.FARGATE.value())) {
                return fargate();
            }
            if (value.equalsIgnoreCase(Backend.MICROVM.name())
                    || value.equalsIgnoreCase(Backend.MICROVM.value())) {
                return microvm();
            }
            throw new RunnerConfigurationException("Unknown backend " + value
                    + " on job record " + record.runId() + "/" + record.jobId());
        }
        if (record.backendHandle() != null && record.backendHandle().contains(":ecs:")) {
            return fargate();
        }
        return microvm();
    }

    private static String observedState(JobRecord record, String backendState) {
        return RunState.CANCELLING.name().equals(record.state())
                ? RunState.CANCELLING.name() : backendState;
    }

    private static RunState terminalStateFor(JobRecord record, RunState backendState) {
        if (RunState.CANCELLING.name().equals(record.state())) {
            return RunState.CANCELLED;
        }
        return backendState;
    }

    private RunState workerState(JobStatus status) {
        RunState state = JobRecords.parseState(status.status());
        if (state != null) {
            return state;
        }
        String raw = status.status() == null ? "" : status.status().trim().toUpperCase(Locale.ROOT);
        return switch (raw) {
            case "SUCCESS", "PASSED" -> RunState.SUCCEEDED;
            case "FAILURE", "ERROR", "TIMED_OUT", "TIMEOUT" -> RunState.FAILED;
            case "CANCELED" -> RunState.CANCELLED;
            // A worker writes this document as its terminal result. An unknown terminal value is
            // not allowed to masquerade as success.
            default -> RunState.FAILED;
        };
    }

    private Map<String, Object> response(String action, JobRecord record, boolean idempotent) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("action", action);
        response.put("runId", record.runId());
        response.put("jobId", record.jobId());
        response.put("state", record.state());
        response.put("status", record.state());
        response.put("terminal", JobRecords.terminal(record));
        response.put("found", true);
        response.put("idempotent", idempotent);
        put(response, "projectName", record.projectName());
        put(response, "backend", record.backend());
        put(response, "backendHandle", record.backendHandle());
        put(response, "planBucket", record.planBucket());
        put(response, "planKey", record.planKey());
        put(response, "logGroupName", record.logGroupName());
        put(response, "logStreamName", record.logStreamName());
        put(response, "artifactPrefix", record.artifactPrefix());
        put(response, "reportPrefix", record.reportPrefix());
        put(response, "failureReason", record.failureReason());
        put(response, "createdAt", record.createdAt());
        put(response, "updatedAt", record.updatedAt());
        put(response, "lastHeartbeatAt", record.lastHeartbeatAt());
        put(response, "expiresAt", record.expiresAt());
        response.put("phaseStates", record.phaseStates());
        response.put("record", mapper.convertValue(record, Map.class));
        return response;
    }

    private RuntimeConfig config() {
        RuntimeConfig current = config;
        if (current == null) {
            synchronized (this) {
                current = config;
                if (current == null) {
                    current = RuntimeConfig.fromEnvironment();
                    config = current;
                }
            }
        }
        return current;
    }

    private JobRecordStore store() {
        JobRecordStore current = store;
        if (current == null) {
            synchronized (this) {
                current = store;
                if (current == null) {
                    current = new DynamoDbJobRecordStore(dynamoDb(), config().requireTableName(),
                            mapper, clock);
                    store = current;
                }
            }
        }
        return current;
    }

    private S3Client s3() {
        S3Client current = s3;
        if (current == null) {
            synchronized (this) {
                current = s3;
                if (current == null) {
                    current = S3Client.builder()
                            .httpClient(UrlConnectionHttpClient.create())
                            .build();
                    s3 = current;
                }
            }
        }
        return current;
    }

    private DynamoDbClient dynamoDb() {
        DynamoDbClient current = dynamoDb;
        if (current == null) {
            synchronized (this) {
                current = dynamoDb;
                if (current == null) {
                    current = DynamoDbClient.builder()
                            .httpClient(UrlConnectionHttpClient.create())
                            .build();
                    dynamoDb = current;
                }
            }
        }
        return current;
    }

    private EcsClient ecs() {
        EcsClient current = ecs;
        if (current == null) {
            synchronized (this) {
                current = ecs;
                if (current == null) {
                    current = EcsClient.builder()
                            .httpClient(UrlConnectionHttpClient.create())
                            .build();
                    ecs = current;
                }
            }
        }
        return current;
    }

    private LambdaMicrovmsClient microvms() {
        LambdaMicrovmsClient current = microvms;
        if (current == null) {
            synchronized (this) {
                current = microvms;
                if (current == null) {
                    current = LambdaMicrovmsClient.builder()
                            .httpClient(UrlConnectionHttpClient.create())
                            .build();
                    microvms = current;
                }
            }
        }
        return current;
    }

    private JobBackend fargate() {
        JobBackend current = fargate;
        if (current == null) {
            synchronized (this) {
                current = fargate;
                if (current == null) {
                    current = new FargateJobBackend(ecs(), config());
                    fargate = current;
                }
            }
        }
        return current;
    }

    private JobBackend microvm() {
        JobBackend current = microvm;
        if (current == null) {
            synchronized (this) {
                current = microvm;
                if (current == null) {
                    current = new MicroVmJobBackend(microvms(), config(), mapper);
                    microvm = current;
                }
            }
        }
        return current;
    }

    private JobStatusReader statusReader() {
        return new JobStatusReader(s3(), config(), mapper);
    }

    private static String action(Map<String, Object> request) {
        // The fixed state machine uses ResultPath ($.start / $.check) and Catch
        // ($.error / $.cancellationError). Recognise those envelopes before the caller's
        // original execution input so the same handler can serve StartJob, CheckJob, and
        // CancelJob even though the execution input itself is unchanged between states.
        if (request.containsKey("cancellationError")) {
            return "cancel";
        }
        if (request.containsKey("error")) {
            return "cancel";
        }
        if (request.containsKey("start") || request.containsKey("check")) {
            return "status";
        }
        String action = first(request, "action", "Action", "operation");
        if (hasText(action)) {
            return action.trim().toLowerCase(Locale.ROOT);
        }
        String source = first(request, "source");
        String detailType = first(request, "detail-type", "detailType");
        if ("aws.events".equals(source)
                || (detailType != null && detailType.toLowerCase(Locale.ROOT)
                        .contains("scheduled event"))) {
            return "reap";
        }
        if (hasText(first(request, "runId", "runID", "run_id"))) {
            // The state machine input may omit action because the initial invocation is
            // unambiguously the start of a run.
            return "start";
        }
        throw new RunnerJobException("Missing action; expected start, status, cancel, or reap");
    }

    private static String first(Map<?, ?> request, String... names) {
        for (String name : names) {
            Object value = value(request, name);
            if (value instanceof String string && hasText(string)) {
                return string;
            }
        }
        return null;
    }

    private static Object value(Map<?, ?> request, String name) {
        if (request.containsKey(name)) {
            return request.get(name);
        }
        // Step Functions wraps task input differently depending on whether a payload template or
        // EventBridge input path is used. Looking one level into these standard envelopes keeps
        // the handler usable without a wrapper Lambda.
        for (String container : new String[] {"detail", "input", "payload", "request"}) {
            Object nested = request.get(container);
            if (nested instanceof Map<?, ?> nestedMap && nestedMap.containsKey(name)) {
                return nestedMap.get(name);
            }
        }
        return null;
    }

    private static String required(String value, String name) {
        if (!hasText(value)) {
            throw new RunnerJobException("Missing required field: " + name);
        }
        return value;
    }

    private static String optional(String value, String fallback) {
        return hasText(value) ? value : fallback;
    }

    private static String firstNonBlank(String first, String second) {
        return hasText(first) ? first : second;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return hasText(message) ? message : error.getClass().getSimpleName();
    }

    private static void put(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private record PlanLocation(String bucket, String key) {
    }

    private record S3Location(String bucket, String key) {

        static S3Location parse(String uri) {
            String value = uri.trim();
            if (!value.startsWith("s3://")) {
                throw new RunnerJobException("Plan location must be an s3:// URI: " + uri);
            }
            String remainder = value.substring("s3://".length());
            int slash = remainder.indexOf('/');
            if (slash <= 0 || slash == remainder.length() - 1) {
                throw new RunnerJobException("Plan location must include bucket and key: "
                        + uri);
            }
            return new S3Location(remainder.substring(0, slash),
                    remainder.substring(slash + 1));
        }
    }
}