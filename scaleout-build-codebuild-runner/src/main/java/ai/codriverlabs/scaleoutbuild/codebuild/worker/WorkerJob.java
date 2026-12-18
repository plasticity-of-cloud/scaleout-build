/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.PhaseResult;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.PhasePlan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

/** Executes one immutable execution plan and writes its authoritative status document. */
public final class WorkerJob {

    private static final ObjectMapper MAPPER = Json.jsonMapper();
    private static final int DEFAULT_TIMEOUT_MINUTES = 60;

    private final S3Client s3;
    private final SecretMasker masker;
    private final JobControl control;
    private final Path workRoot;

    public WorkerJob(S3Client s3, SecretMasker masker, JobControl control, Path workRoot) {
        this.s3 = s3;
        this.masker = masker;
        this.control = control;
        this.workRoot = workRoot;
    }

    private record CollectedOutputs(List<String> artifacts, List<String> reports,
            List<String> errors) {
    }

    /**
     * Runs the job. The returned status is SUCCEEDED only when the worker completed the plan and
     * wrote the status document successfully; any runner-internal failure produces FAILED.
     */
    public JobStatus run(String planUri) {
        return run(planUri, null, null);
    }

    /**
     * Runs the job with an optional deployment-provided DynamoDB table name (the MicroVM hook
     * payload carries it because the VM has no launcher-provided environment).
     */
    public JobStatus run(String planUri, String heartbeatTable) {
        return run(planUri, heartbeatTable, null);
    }

    /**
     * Runs the job with optional hook-provided table and status bucket. Fargate supplies the
     * status bucket through the environment; MicroVM supplies it in the hook payload.
     */
    public JobStatus run(String planUri, String heartbeatTable, String statusBucketOverride) {
        long startedNanos = System.nanoTime();
        String startedAt = Instant.now().toString();
        ExecutionPlan plan = null;
        String runId = "unknown";
        String jobId = "main";
        String outputBucket = null;
        String statusBucket = null;
        Path runRoot = null;
        Path workspace = null;
        boolean sourceReady = false;
        boolean outputsCollected = false;
        Heartbeat heartbeat = null;
        PersistentBashSession shell = null;

        List<PhaseResult> phaseResults = new ArrayList<>();
        List<String> artifactKeys = new ArrayList<>();
        List<String> reportKeys = new ArrayList<>();
        boolean jobFailed = false;
        boolean cancelled = false;
        String failureReason = null;
        int exitCode = 0;
        String imageDigest = null;

        try {
            S3Uris planLocation = S3Uris.parse(planUri);
            plan = loadPlan(planLocation);
            runId = plan.runId() == null || plan.runId().isBlank()
                    ? "unknown-" + ProcessHandle.current().pid() : plan.runId();
            jobId = plan.jobId() == null || plan.jobId().isBlank() ? "main" : plan.jobId();
            outputBucket = outputBucket(plan, planLocation);
            statusBucket = firstNonBlank(statusBucketOverride,
                    System.getenv("SCALEOUT_RUNNER_STATUS_BUCKET"), outputBucket);

            runRoot = workRoot.resolve(S3Keys.safeSegment(runId))
                    .resolve(S3Keys.safeSegment(jobId));
            deleteRecursively(runRoot);
            workspace = runRoot.resolve("src");
            Files.createDirectories(workspace);

            heartbeat = Heartbeat.startIfConfigured(runId, jobId, heartbeatTable);
            heartbeat.updateState("STARTING");

            WorkerLog.info("Starting job " + runId + "/" + jobId + " (backend "
                    + plan.backend() + ", timeout " + plan.timeoutMinutes() + "m)");
            SourceBundle.downloadAndExtract(s3, plan, workspace);
            sourceReady = true;

            Map<String, String> environment = EnvironmentResolver.resolve(plan, workspace, runId,
                    jobId, startedAt, masker);

            long timeoutMinutes = plan.timeoutMinutes() > 0 ? plan.timeoutMinutes()
                    : DEFAULT_TIMEOUT_MINUTES;
            // The backend's absolute expiry starts at launch, so the worker's phase budget must
            // include source download and setup time. Otherwise a slow setup could push the
            // worker's deadline past the reaper's and get the job killed during collection.
            long deadlineNanos = startedNanos + TimeUnit.MINUTES.toNanos(timeoutMinutes);
            shell = new PersistentBashSession(workspace, environment, System.out, System.err);
            PhaseExecutor phases = new PhaseExecutor(shell);

            heartbeat.updateState("RUNNING");
            for (PhasePlan phase : orderedPhases(plan.phases())) {
                PhaseExecutor.PhaseOutcome outcome;
                try {
                    outcome = phases.execute(phase, !jobFailed, deadlineNanos, control);
                } catch (JobControl.CancelledException e) {
                    cancelled = true;
                    failureReason = "job cancelled";
                    break;
                }
                phaseResults.add(outcome.toPhaseResult());
                heartbeat.updatePhases(phaseResults);
                if (!outcome.success()) {
                    jobFailed = true;
                    if (outcome.exitCode() > 0) {
                        exitCode = outcome.exitCode();
                    }
                    if (failureReason == null) {
                        failureReason = PhaseExecutor.failureReason(outcome);
                    }
                    if (outcome.timedOut()) {
                        break;
                    }
                    String action = phase.onFailure() == null ? "ABORT"
                            : phase.onFailure().trim().toUpperCase(Locale.ROOT);
                    if ("CONTINUE".equals(action)) {
                        WorkerLog.phase(phase.name(),
                                "failed with on-failure=CONTINUE; continuing");
                        continue;
                    }
                    // ABORT (and any unknown value) stops the job; collection still runs below.
                    break;
                }
            }

            if (!cancelled) {
                heartbeat.updateState("COLLECTING");
            }
            outputsCollected = true;
            CollectedOutputs outputs = collectOutputs(plan, runId, outputBucket, workspace);
            artifactKeys.addAll(outputs.artifacts());
            reportKeys.addAll(outputs.reports());
            if (!outputs.errors().isEmpty()) {
                jobFailed = true;
                if (exitCode == 0) {
                    exitCode = 1;
                }
                if (failureReason == null) {
                    failureReason = outputs.errors().get(0);
                }
            }

            if (control.isCancelled()) {
                cancelled = true;
            }
            if (cancelled) {
                jobFailed = true;
                if (failureReason == null) {
                    failureReason = "job cancelled";
                }
            } else if (!jobFailed && plan.docker() != null && plan.docker().required()) {
                imageDigest = DockerImageInspector.inspect(plan.docker(), workspace, environment);
                if (imageDigest == null && plan.docker().repository() != null
                        && !plan.docker().repository().isBlank()) {
                    jobFailed = true;
                    if (exitCode == 0) {
                        exitCode = 1;
                    }
                    if (failureReason == null) {
                        failureReason = "Docker job completed but image "
                                + plan.docker().repository() + ":"
                                + (plan.docker().imageTag() == null
                                        ? "latest" : plan.docker().imageTag())
                                + " was not found locally. Build/tag/push that image in the "
                                + "buildspec or set runner.docker.repository/imageTag to the "
                                + "image the buildspec produces.";
                    }
                }
            }

            String status = cancelled ? RunState.CANCELLED.name()
                    : jobFailed ? RunState.FAILED.name() : RunState.SUCCEEDED.name();
            if (RunState.SUCCEEDED.name().equals(status)) {
                exitCode = 0;
            } else if (exitCode == 0) {
                exitCode = 1;
            }
            JobStatus jobStatus = new JobStatus(runId, jobId, status, exitCode, startedAt,
                    Instant.now().toString(), phaseResults, artifactKeys, reportKeys,
                    masker.mask(failureReason), imageDigest);

            try {
                StatusWriter.write(s3, statusBucket, plan.storagePrefix(), runId, jobId,
                        jobStatus);
            } catch (RuntimeException e) {
                WorkerLog.error("Failed to write terminal status", e);
                JobStatus failed = new JobStatus(runId, jobId, RunState.FAILED.name(), 1,
                        startedAt, Instant.now().toString(), phaseResults, artifactKeys,
                        reportKeys, masker.mask("failed to write status.json: " + e.getMessage()),
                        imageDigest);
                if (heartbeat != null) {
                    heartbeat.terminal(failed);
                }
                return failed;
            }
            if (heartbeat != null) {
                heartbeat.terminal(jobStatus);
            }
            WorkerLog.info("Job " + runId + "/" + jobId + " finished with " + status
                    + " (exit " + exitCode + ")");
            return jobStatus;
        } catch (JobControl.CancelledException e) {
            cancelled = true;
            failureReason = "job cancelled";
        } catch (Throwable t) {
            WorkerLog.error("Worker failed", t);
            jobFailed = true;
            if (failureReason == null) {
                failureReason = t.getMessage() == null ? t.getClass().getSimpleName()
                        : t.getMessage();
            }
        }

        // Error path: attempt collection only if the source was successfully prepared, then write
        // a FAILED/CANCELLED status when enough plan information is known.
        if (plan != null && sourceReady && !outputsCollected) {
            try {
                if (heartbeat != null && !cancelled) {
                    heartbeat.updateState("COLLECTING");
                }
                CollectedOutputs outputs = collectOutputs(plan, runId, outputBucket, workspace);
                artifactKeys.addAll(outputs.artifacts());
                reportKeys.addAll(outputs.reports());
                if (!outputs.errors().isEmpty() && failureReason == null) {
                    failureReason = outputs.errors().get(0);
                }
            } catch (RuntimeException e) {
                WorkerLog.error("Artifact/report collection failed", e);
            }
        }

        String status = cancelled ? RunState.CANCELLED.name() : RunState.FAILED.name();
        if (exitCode == 0) {
            exitCode = 1;
        }
        JobStatus failed = new JobStatus(runId, jobId, status, exitCode, startedAt,
                Instant.now().toString(), phaseResults, artifactKeys, reportKeys,
                masker.mask(failureReason),
                imageDigest);
        if (statusBucket != null) {
            try {
                StatusWriter.write(s3, statusBucket, plan.storagePrefix(), runId, jobId, failed);
            } catch (RuntimeException e) {
                WorkerLog.error("Failed to write terminal status", e);
            }
        }
        if (heartbeat != null) {
            heartbeat.terminal(failed);
        } else if (plan != null) {
            try {
                Heartbeat late = Heartbeat.startIfConfigured(runId, jobId, heartbeatTable);
                late.terminal(failed);
            } catch (RuntimeException ignored) {
                // Best-effort heartbeat.
            }
        }
        return failed;
    }

    private CollectedOutputs collectOutputs(ExecutionPlan plan, String runId, String bucket,
            Path workspace) {
        List<String> errors = new ArrayList<>();
        ArtifactCollector.CollectionResult artifacts = ArtifactCollector.collect(s3, bucket, runId,
                plan, workspace);
        errors.addAll(artifacts.errors());
        ReportCollector.CollectionResult reports = ReportCollector.collect(s3, bucket, runId,
                plan, workspace);
        errors.addAll(reports.errors());
        return new CollectedOutputs(artifacts.keys(), reports.keys(), errors);
    }

    private ExecutionPlan loadPlan(S3Uris location) throws IOException {
        byte[] bytes = s3.getObjectAsBytes(GetObjectRequest.builder()
                .bucket(location.bucket())
                .key(location.key())
                .build()).asByteArray();
        JsonNode node = MAPPER.readTree(bytes);
        if (node.isObject() && !node.has("projectName") && node.has("project")) {
            ((ObjectNode) node).set("projectName", node.get("project"));
        }
        ExecutionPlan plan = MAPPER.treeToValue(node, ExecutionPlan.class);
        if (plan.schemaVersion() > 1) {
            throw new WorkerException("Unsupported execution plan schema version: "
                    + plan.schemaVersion());
        }
        return plan;
    }

    private static String outputBucket(ExecutionPlan plan, S3Uris planLocation) {
        if (plan.workspace() != null && plan.workspace().bucket() != null
                && !plan.workspace().bucket().isBlank()) {
            return plan.workspace().bucket();
        }
        if (plan.source() != null && plan.source().bucket() != null
                && !plan.source().bucket().isBlank()) {
            return plan.source().bucket();
        }
        return planLocation.bucket();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static List<PhasePlan> orderedPhases(List<PhasePlan> phases) {
        List<PhasePlan> ordered = new ArrayList<>(phases);
        ordered.sort(Comparator.comparingInt(WorkerJob::phaseOrder));
        return ordered;
    }

    private static int phaseOrder(PhasePlan phase) {
        return switch (phase.name() == null ? "" : phase.name()) {
            case "install" -> 0;
            case "pre_build" -> 1;
            case "build" -> 2;
            case "post_build" -> 3;
            default -> 4;
        };
    }

    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path entry : walk.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(entry);
                } catch (IOException ignored) {
                    // Best-effort cleanup.
                }
            }
        } catch (IOException e) {
            throw new WorkerException("Failed to clean workspace " + path + ": "
                    + e.getMessage(), e);
        }
    }
}