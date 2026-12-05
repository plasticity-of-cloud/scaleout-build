/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.Backend;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Scheduled orphan cleanup.
 *
 * <p>The reaper deliberately does not refresh {@code lastHeartbeatAt}. Heartbeats belong to the
 * job's active Step Functions/status-polling path, so a dead control plane cannot keep a job alive
 * by virtue of the reaper itself continuing to run.
 */
public final class JobReaper {

    private static final Logger LOG = LoggerFactory.getLogger(JobReaper.class);

    private final JobRecordStore store;
    private final Supplier<JobBackend> fargate;
    private final Supplier<JobBackend> microvm;
    private final RuntimeConfig config;
    private final JobStatusReader statusReader;
    private final Clock clock;

    public JobReaper(JobRecordStore store, JobBackend fargate, JobBackend microvm,
                     S3Client s3, RuntimeConfig config) {
        this(store, fargate, microvm, new JobStatusReader(s3, config,
                ai.codriverlabs.scaleoutbuild.codebuild.Json.jsonMapper()), config,
                Clock.systemUTC());
    }

    JobReaper(JobRecordStore store, JobBackend fargate, JobBackend microvm,
              JobStatusReader statusReader, RuntimeConfig config, Clock clock) {
        this(store, () -> fargate, () -> microvm, statusReader, config, clock);
    }

    /** Supplier form lets the Lambda create only the backend a record actually needs. */
    JobReaper(JobRecordStore store, Supplier<JobBackend> fargate,
              Supplier<JobBackend> microvm, JobStatusReader statusReader,
              RuntimeConfig config, Clock clock) {
        if (store == null) {
            throw new IllegalArgumentException("store");
        }
        if (config == null) {
            throw new IllegalArgumentException("config");
        }
        this.store = store;
        this.fargate = fargate == null ? () -> null : fargate;
        this.microvm = microvm == null ? () -> null : microvm;
        this.statusReader = statusReader;
        this.config = config;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ReapResult reap() {
        List<JobRecord> records = store.scanNonTerminal();
        int expired = 0;
        int settled = 0;
        int running = 0;
        List<String> expiredJobs = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        for (JobRecord record : records) {
            Instant now = Instant.now(clock);
            String nowText = now.toString();
            try {
                if (JobRecords.terminal(record)) {
                    // The scan filter uses the duplicated state attribute, which a late worker
                    // heartbeat can move back to RUNNING. The JSON document's control-plane
                    // terminal state remains authoritative.
                    continue;
                }
                // Absolute and heartbeat expiry must remain enforceable even if the status
                // bucket is temporarily unavailable. Read the worker result first so a
                // completed job is not misreported as expired when S3 is healthy, but hold any
                // read failure until after the expiry check.
                Optional<JobStatus> status = Optional.empty();
                RuntimeException statusFailure = null;
                try {
                    status = statusReader.read(record);
                } catch (RuntimeException e) {
                    statusFailure = e;
                    LOG.warn("Reaper could not read status for {}/{}: {}",
                            record.runId(), record.jobId(), e.getMessage());
                }
                if (status.isPresent()) {
                    RunState workerState = JobRecords.parseState(status.get().status());
                    if (workerState != null && workerState.terminal()) {
                        String reason = status.get().failureReason();
                        if (workerState != RunState.FAILED
                                && workerState != RunState.SUCCEEDED && reason == null) {
                            reason = record.failureReason();
                        }
                        store.save(JobRecords.terminal(record, workerState, nowText, reason,
                                JobRecords.phaseStates(status.get())));
                        settled++;
                        continue;
                    }
                }

                String expiryReason = expiryReason(record, now);
                if (expiryReason != null) {
                    String recoveredHandle = stopBackend(record, expiryReason, nowText);
                    if (recoveredHandle == null && !hasText(record.backendHandle())) {
                        // The backend launch may have succeeded just before the handle write
                        // failed. Do not declare the job cleaned up while the resource could
                        // still be alive; retry discovery until the backend's maximum lifetime
                        // plus a grace period, then record that cleanup could not be confirmed.
                        Instant expiresAt = JobRecords.instant(record.expiresAt());
                        Instant hardDeadline = expiresAt == null ? now
                                : expiresAt.plus(config.cleanupGrace());
                        if (now.isAfter(hardDeadline)) {
                            JobRecord expiredRecord = JobRecords.terminal(record,
                                    RunState.EXPIRED, nowText,
                                    expiryReason + "; backend cleanup could not be confirmed",
                                    record.phaseStates());
                            store.save(expiredRecord);
                            expired++;
                            expiredJobs.add(record.runId() + "/" + record.jobId());
                        } else {
                            store.save(JobRecords.withFailureReason(record,
                                    expiryReason + "; backend handle is unavailable, retrying "
                                            + "discovery", nowText));
                        }
                        continue;
                    }
                    JobRecord expiring = hasText(record.backendHandle())
                            ? record
                            : JobRecords.withBackendHandle(record, recoveredHandle, nowText);
                    store.save(JobRecords.terminal(expiring, RunState.EXPIRED, nowText,
                            expiryReason, expiring.phaseStates()));
                    expired++;
                    expiredJobs.add(record.runId() + "/" + record.jobId());
                    continue;
                }
                if (statusFailure != null) {
                    throw statusFailure;
                }

                if (!hasText(record.backendHandle())) {
                    Optional<String> discovered = backendFor(record).discoverHandle(record);
                    if (discovered.isPresent()) {
                        record = JobRecords.withBackendHandle(record, discovered.get(), nowText);
                        store.save(record);
                    }
                }
                if (hasText(record.backendHandle())) {
                    JobBackend backend = backendFor(record);
                    JobBackend.PollResult poll = backend.poll(record);
                    if (poll.terminal()) {
                        String reason = poll.reason();
                        if (poll.state() == RunState.FAILED && reason == null) {
                            reason = "backend reported " + poll.backendState();
                        }
                        store.save(JobRecords.terminal(record,
                                terminalStateFor(record, poll.state()), nowText, reason,
                                record.phaseStates()));
                        settled++;
                    } else {
                        String state = observedState(record, poll.state().name());
                        if (!state.equals(record.state())) {
                            store.save(JobRecords.reconciled(record, state, nowText));
                        }
                        running++;
                    }
                } else {
                    running++;
                }
            } catch (RuntimeException e) {
                errors.add(record.runId() + "/" + record.jobId() + ": " + e.getMessage());
                LOG.warn("Reaper could not process {}/{}: {}",
                        record.runId(), record.jobId(), e.getMessage());
                try {
                    store.save(JobRecords.withFailureReason(record,
                            "Reaper: " + e.getMessage(), nowText));
                } catch (RuntimeException saveFailure) {
                    LOG.warn("Could not record reaper failure for {}/{}: {}",
                            record.runId(), record.jobId(), saveFailure.getMessage());
                }
            }
        }
        return new ReapResult(records.size(), expired, settled, running, expiredJobs, errors);
    }

    private String expiryReason(JobRecord record, Instant now) {
        Instant expiresAt = JobRecords.instant(record.expiresAt());
        if (expiresAt != null && !now.isBefore(expiresAt)) {
            return "absolute job expiry reached at " + expiresAt;
        }
        Duration timeout = config.heartbeatTimeout();
        if (timeout == null || timeout.isZero()) {
            return null;
        }
        Instant heartbeat = JobRecords.instant(record.lastHeartbeatAt());
        if (heartbeat == null) {
            heartbeat = JobRecords.instant(record.updatedAt());
        }
        if (heartbeat == null) {
            heartbeat = JobRecords.instant(record.createdAt());
        }
        if (heartbeat != null && !now.isBefore(heartbeat.plus(timeout))) {
            return "control-plane heartbeat timed out after " + timeout.toSeconds()
                    + "s (last heartbeat " + heartbeat + ")";
        }
        return null;
    }

    private String stopBackend(JobRecord record, String reason, String now) {
        JobBackend backend = backendFor(record);
        String handle = record.backendHandle();
        if (!hasText(handle)) {
            Optional<String> discovered = backend.discoverHandle(record);
            if (discovered.isEmpty()) {
                return null;
            }
            handle = discovered.get();
        }
        JobRecord target = hasText(record.backendHandle())
                ? record : JobRecords.withBackendHandle(record, handle, now);
        backend.stop(target, reason);
        return handle;
    }

    private JobBackend backendFor(JobRecord record) {
        String backend = record.backend();
        if (backend != null) {
            if (backend.equalsIgnoreCase(Backend.FARGATE.name())
                    || backend.equalsIgnoreCase(Backend.FARGATE.value())) {
                JobBackend selected = fargate.get();
                if (selected == null) {
                    throw new RunnerConfigurationException("Fargate backend is not configured");
                }
                return selected;
            }
            if (backend.equalsIgnoreCase(Backend.MICROVM.name())
                    || backend.equalsIgnoreCase(Backend.MICROVM.value())) {
                JobBackend selected = microvm.get();
                if (selected == null) {
                    throw new RunnerConfigurationException("MicroVM backend is not configured");
                }
                return selected;
            }
        }
        // Defensive fallback for records written before the backend field was populated.
        if (hasText(record.backendHandle()) && record.backendHandle().contains(":ecs:")) {
            JobBackend selected = fargate.get();
            if (selected != null) {
                return selected;
            }
        }
        JobBackend microvmBackend = microvm.get();
        if (microvmBackend != null) {
            return microvmBackend;
        }
        JobBackend fargateBackend = fargate.get();
        if (fargateBackend != null) {
            return fargateBackend;
        }
        throw new RunnerConfigurationException("No job backend is configured for "
                + record.runId() + "/" + record.jobId());
    }

    private static RunState terminalStateFor(JobRecord record, RunState backendState) {
        if (RunState.CANCELLING.name().equals(record.state())) {
            return RunState.CANCELLED;
        }
        return backendState;
    }

    private static String observedState(JobRecord record, String backendState) {
        return RunState.CANCELLING.name().equals(record.state())
                ? RunState.CANCELLING.name() : backendState;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Reap summary intended for the scheduled Lambda's logs and response. */
    public record ReapResult(
            int scanned,
            int expired,
            int settled,
            int running,
            List<String> expiredJobs,
            List<String> errors) {

        public ReapResult {
            expiredJobs = expiredJobs == null ? List.of() : List.copyOf(expiredJobs);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }
}