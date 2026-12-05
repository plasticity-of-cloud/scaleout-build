/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.Backend;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CloudWatchLogging;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.IdlePolicy;
import software.amazon.awssdk.services.lambdamicrovms.model.ListMicrovmsRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmItem;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.ResourceConflictException;
import software.amazon.awssdk.services.lambdamicrovms.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;

/**
 * Runs one job in one Lambda MicroVM.
 *
 * <p>The {@code /run} hook receives only the plan location and run identity. It must not receive
 * resolved environment variables or secrets. The hook starts the same worker entry point used by
 * Fargate, which downloads the plan before resolving parameter-store or secrets-manager references.
 */
public final class MicroVmJobBackend implements JobBackend {

    private final LambdaMicrovmsClient microvms;
    private final RuntimeConfig config;
    private final ObjectMapper mapper;

    public MicroVmJobBackend(LambdaMicrovmsClient microvms, RuntimeConfig config) {
        this(microvms, config, Json.jsonMapper());
    }

    public MicroVmJobBackend(LambdaMicrovmsClient microvms, RuntimeConfig config,
                             ObjectMapper mapper) {
        if (microvms == null) {
            throw new IllegalArgumentException("microvms");
        }
        if (config == null) {
            throw new IllegalArgumentException("config");
        }
        this.microvms = microvms;
        this.config = config;
        this.mapper = mapper == null ? Json.jsonMapper() : mapper;
    }

    public MicroVmJobBackend(LambdaMicrovmsClient microvms) {
        this(microvms, RuntimeConfig.fromEnvironment());
    }

    @Override
    public Backend backend() {
        return Backend.MICROVM;
    }

    @Override
    public LaunchResult launch(LaunchRequest request) {
        if (request.plan().backend() != Backend.MICROVM) {
            throw new JobBackendException("MicroVM backend cannot run plan for "
                    + request.plan().backend());
        }
        String imageArn = config.requireMicrovmImageArn();
        String imageVersion = config.requireMicrovmImageVersion();
        String executionRoleArn = config.requireMicrovmExecutionRoleArn();
        String logGroup = logGroup(request);
        String logStream = logStream(request);
        int maximumDurationSeconds = maximumDurationSeconds(request.plan());

        String payload = payload(request, logGroup);
        RunMicrovmRequest.Builder builder = RunMicrovmRequest.builder()
                .imageIdentifier(imageArn)
                .imageVersion(imageVersion)
                .executionRoleArn(executionRoleArn)
                .runHookPayload(payload)
                // Idle is measured by traffic through the MicroVM proxy. The /run hook starts
                // the worker asynchronously, so a short idle budget would kill the compile after
                // the hook returned. Match the absolute maximum, as the native MicroVM launcher
                // does; the platform then only terminates a genuinely stalled worker.
                .idlePolicy(IdlePolicy.builder()
                        .maxIdleDurationSeconds(maximumDurationSeconds)
                        .suspendedDurationSeconds(0)
                        .autoResumeEnabled(false)
                        .build())
                .maximumDurationInSeconds(maximumDurationSeconds)
                .clientToken(clientToken(request))
                .logging(Logging.builder()
                        .cloudWatch(CloudWatchLogging.builder()
                                .logGroup(logGroup)
                                .logStream(logStream)
                                .build())
                        .build());
        if (hasText(config.microvmVpcEgressConnectorArn())) {
            builder.egressNetworkConnectors(List.of(config.microvmVpcEgressConnectorArn()));
        }

        try {
            RunMicrovmResponse response = microvms.runMicrovm(builder.build());
            if (!hasText(response.microvmId())) {
                throw new JobBackendException("RunMicrovm returned no microvmId");
            }
            return new LaunchResult(response.microvmId(), logGroup, logStream,
                    response.endpoint());
        } catch (JobBackendException e) {
            throw e;
        } catch (SdkException e) {
            throw new JobBackendException("RunMicrovm failed: " + e.getMessage(), e);
        }
    }

    @Override
    public PollResult poll(JobRecord record) {
        if (!hasText(record.backendHandle())) {
            return PollResult.failed("NO_HANDLE", null,
                    "MicroVM record has no microvmId");
        }
        GetMicrovmResponse response;
        try {
            response = microvms.getMicrovm(GetMicrovmRequest.builder()
                    .microvmIdentifier(record.backendHandle())
                    .build());
        } catch (ResourceNotFoundException e) {
            return PollResult.failed("NOT_FOUND", null,
                    "MicroVM no longer exists before a status document was written");
        } catch (SdkException e) {
            throw new JobBackendException("GetMicrovm failed: " + e.getMessage(), e);
        }

        MicrovmState state = response.state();
        String rawState = state == null ? "UNKNOWN" : state.toString();
        if (state == MicrovmState.PENDING) {
            return PollResult.starting(rawState);
        }
        if (state == MicrovmState.RUNNING) {
            return PollResult.running(rawState);
        }
        if (state == MicrovmState.TERMINATING) {
            return PollResult.running(rawState);
        }
        if (state == MicrovmState.TERMINATED) {
            return PollResult.failed(rawState, null,
                    "MicroVM terminated before writing status.json"
                            + reasonSuffix(response.stateReason()));
        }
        if (state == MicrovmState.SUSPENDING || state == MicrovmState.SUSPENDED) {
            return PollResult.failed(rawState, null,
                    "MicroVM suspended unexpectedly; this runner does not use suspend/resume"
                            + reasonSuffix(response.stateReason()));
        }
        return PollResult.running(rawState);
    }

    @Override
    public java.util.Optional<String> discoverHandle(JobRecord record) {
        String imageArn = config.microvmImageArn();
        String imageVersion = config.microvmImageVersion();
        if (!hasText(imageArn) || !hasText(imageVersion) || !hasText(record.createdAt())) {
            return java.util.Optional.empty();
        }
        Instant createdAt;
        try {
            createdAt = Instant.parse(record.createdAt());
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
        Instant earliest = createdAt.minusSeconds(300);
        Instant latest = latestFor(record, createdAt.plusSeconds(2 * 3600L + 900L));

        List<MicrovmItem> matches = new ArrayList<>();
        String nextToken = null;
        do {
            var request = ListMicrovmsRequest.builder()
                    .imageIdentifier(imageArn)
                    .imageVersion(imageVersion);
            if (nextToken != null) {
                request.nextToken(nextToken);
            }
            var response = microvms.listMicrovms(request.build());
            for (MicrovmItem item : response.items()) {
                if (item.microvmId() == null || item.startedAt() == null) {
                    continue;
                }
                if (item.state() != MicrovmState.PENDING
                        && item.state() != MicrovmState.RUNNING
                        && item.state() != MicrovmState.TERMINATING) {
                    continue;
                }
                Instant started = item.startedAt();
                if (!started.isBefore(earliest) && !started.isAfter(latest)) {
                    matches.add(item);
                }
            }
            nextToken = response.nextToken();
        } while (hasText(nextToken));

        // There is no caller-visible payload or tag on a listed MicroVM. Only recover when the
        // launch window and image identify exactly one candidate; never guess between tenants.
        return matches.size() == 1
                ? java.util.Optional.of(matches.get(0).microvmId())
                : java.util.Optional.empty();
    }

    @Override
    public void stop(JobRecord record, String reason) {
        if (!hasText(record.backendHandle())) {
            return;
        }
        try {
            microvms.terminateMicrovm(TerminateMicrovmRequest.builder()
                    .microvmIdentifier(record.backendHandle())
                    .build());
        } catch (ResourceNotFoundException e) {
            // Already terminated. Cancellation and the reaper are both intentionally idempotent.
        } catch (ResourceConflictException e) {
            // A concurrent terminate (or a terminal state transition) already satisfies the
            // request. Treat it as success so repeated cancellation remains idempotent.
        } catch (SdkException e) {
            throw new JobBackendException("TerminateMicrovm failed: " + e.getMessage(), e);
        }
    }

    private String payload(LaunchRequest request, String logGroup) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", 1);
        payload.put("runId", request.runId());
        payload.put("jobId", request.jobId());
        // Include both the URI and its components so the hook server can use its preferred
        // S3 helper without ever receiving the plan's environment or secret references.
        payload.put("plan", request.planUri());
        payload.put("planUri", request.planUri());
        payload.put("planS3Uri", request.planUri());
        payload.put("planBucket", request.planBucket());
        payload.put("planKey", request.planKey());
        Map<String, String> planLocation = new LinkedHashMap<>();
        planLocation.put("uri", request.planUri());
        planLocation.put("bucket", request.planBucket());
        planLocation.put("key", request.planKey());
        payload.put("planLocation", planLocation);
        payload.put("statusBucket", request.statusBucket());
        payload.put("statusKey", request.statusKey());
        payload.put("logGroupName", logGroup);
        ExecutionPlan plan = request.plan();
        if (plan.workspace() != null) {
            Map<String, String> workspace = new LinkedHashMap<>();
            workspace.put("bucket", plan.workspace().bucket());
            workspace.put("prefix", plan.workspace().prefix());
            payload.put("workspace", workspace);
        }
        // Intentionally no environment map: only parameter/secret references live in the plan,
        // and the worker resolves those references inside the isolation boundary.
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new JobBackendException("Failed to serialize MicroVM run hook payload",
                    e);
        }
    }

    private int maximumDurationSeconds(ExecutionPlan plan) {
        int timeoutMinutes = plan.timeoutMinutes() > 0
                ? plan.timeoutMinutes() : config.defaultTimeoutMinutes();
        long seconds = timeoutMinutes * 60L + config.cleanupGrace().toSeconds();
        return (int) Math.min(Integer.MAX_VALUE, Math.max(60L, seconds));
    }

    private String logGroup(LaunchRequest request) {
        if (hasText(config.logGroupName())) {
            return config.logGroupName();
        }
        if (hasText(request.logGroupName())) {
            return request.logGroupName();
        }
        if (hasText(request.plan().logGroupName())) {
            return request.plan().logGroupName();
        }
        return config.requireLogGroupName();
    }

    private static String logStream(LaunchRequest request) {
        return request.runId() + "-" + request.jobId();
    }

    private static String clientToken(LaunchRequest request) {
        String source = request.runId() + "\u0000" + request.jobId();
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String reasonSuffix(String reason) {
        return hasText(reason) ? ": " + reason : "";
    }

    private static Instant latestFor(JobRecord record, Instant fallback) {
        if (!hasText(record.expiresAt())) {
            return fallback;
        }
        try {
            return Instant.parse(record.expiresAt()).plusSeconds(900);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}