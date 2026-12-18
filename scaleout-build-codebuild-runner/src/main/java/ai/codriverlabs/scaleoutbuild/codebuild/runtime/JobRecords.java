/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.PhaseResult;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Immutable-record update helpers. Keeping the updates here avoids a partially mutated record. */
final class JobRecords {

    private JobRecords() {
    }

    static JobRecord create(String runId, String jobId, String projectName, String backend,
                            String planBucket, String planKey, String logGroupName,
                            String artifactPrefix, String reportPrefix,
                            String now, String expiresAt) {
        return new JobRecord(runId, jobId, projectName, backend, RunState.STARTING.name(),
                planBucket, planKey, null, logGroupName, null, artifactPrefix, reportPrefix,
                null, now, now, now, expiresAt, Map.of());
    }

    static JobRecord launched(JobRecord record, String state, String backendHandle,
                              String logGroupName, String logStreamName,
                              String now, String expiresAt) {
        return new JobRecord(record.runId(), record.jobId(), record.projectName(),
                record.backend(), state, record.planBucket(), record.planKey(), backendHandle,
                logGroupName, logStreamName, record.artifactPrefix(), record.reportPrefix(),
                record.failureReason(), record.createdAt(), now, now, expiresAt,
                record.phaseStates());
    }

    static JobRecord observed(JobRecord record, String state, String now) {
        return observed(record, state, now, record.failureReason(), record.phaseStates());
    }

    static JobRecord observed(JobRecord record, String state, String now,
                              String failureReason, Map<String, String> phaseStates) {
        return new JobRecord(record.runId(), record.jobId(), record.projectName(),
                record.backend(), state, record.planBucket(), record.planKey(),
                record.backendHandle(), record.logGroupName(), record.logStreamName(),
                record.artifactPrefix(), record.reportPrefix(), failureReason,
                record.createdAt(), now, now, record.expiresAt(), phaseStates);
    }

    static JobRecord failed(JobRecord record, String now, String failureReason) {
        return observed(record, RunState.FAILED.name(), now, failureReason,
                record.phaseStates());
    }

    /** Update observed backend state without manufacturing a control-plane heartbeat. */
    static JobRecord reconciled(JobRecord record, String state, String now) {
        return new JobRecord(record.runId(), record.jobId(), record.projectName(),
                record.backend(), state, record.planBucket(), record.planKey(),
                record.backendHandle(), record.logGroupName(), record.logStreamName(),
                record.artifactPrefix(), record.reportPrefix(), record.failureReason(),
                record.createdAt(), now, record.lastHeartbeatAt(), record.expiresAt(),
                record.phaseStates());
    }

    /** Record a retryable reaper/backend error without changing lifecycle state or heartbeat. */
    static JobRecord withFailureReason(JobRecord record, String failureReason, String now) {
        return new JobRecord(record.runId(), record.jobId(), record.projectName(),
                record.backend(), record.state(), record.planBucket(), record.planKey(),
                record.backendHandle(), record.logGroupName(), record.logStreamName(),
                record.artifactPrefix(), record.reportPrefix(), failureReason,
                record.createdAt(), now, record.lastHeartbeatAt(), record.expiresAt(),
                record.phaseStates());
    }

    /** Attach a handle recovered by backend discovery without changing lifecycle or heartbeat. */
    static JobRecord withBackendHandle(JobRecord record, String backendHandle, String now) {
        return new JobRecord(record.runId(), record.jobId(), record.projectName(),
                record.backend(), record.state(), record.planBucket(), record.planKey(),
                backendHandle, record.logGroupName(), record.logStreamName(),
                record.artifactPrefix(), record.reportPrefix(), record.failureReason(),
                record.createdAt(), now, record.lastHeartbeatAt(), record.expiresAt(),
                record.phaseStates());
    }

    static JobRecord terminal(JobRecord record, RunState state, String now,
                              String failureReason, Map<String, String> phaseStates) {
        return observed(record, state.name(), now, failureReason, phaseStates);
    }

    static Map<String, String> phaseStates(JobStatus status) {
        if (status == null || status.phases() == null || status.phases().isEmpty()) {
            return Map.of();
        }
        Map<String, String> phases = new LinkedHashMap<>();
        for (PhaseResult phase : status.phases()) {
            if (phase == null || phase.name() == null) {
                continue;
            }
            String value = phase.status();
            if (phase.exitCode() != 0) {
                value += "(exitCode=" + phase.exitCode() + ")";
            }
            phases.put(phase.name(), value);
        }
        return Map.copyOf(phases);
    }

    static RunState parseState(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return RunState.valueOf(value.trim().toUpperCase().replace('-', '_'));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static Instant instant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException ignored) {
            // Older records may have used epoch seconds for one of the duplicated attributes.
        }
        try {
            return Instant.ofEpochSecond(Long.parseLong(value.trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    static boolean terminal(JobRecord record) {
        RunState state = parseState(record.state());
        return state != null && state.terminal();
    }
}