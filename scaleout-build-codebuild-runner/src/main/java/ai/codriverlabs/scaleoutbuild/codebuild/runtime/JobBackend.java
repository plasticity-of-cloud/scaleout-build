/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.Backend;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import java.util.Objects;
import java.util.Optional;

/**
 * The compute-plane abstraction used by the control-plane Lambda.
 *
 * <p>Implementations launch exactly one job and never interpret buildspec commands. Worker status
 * in S3 remains the authoritative result; a backend's own terminal state is the fallback for a
 * crashed worker.
 */
public interface JobBackend {

    /** The plan backend this implementation serves. */
    Backend backend();

    /** Launch one unit of compute and return its durable handle. */
    LaunchResult launch(LaunchRequest request);

    /** Read the backend's current state for a previously launched job. */
    PollResult poll(JobRecord record);

    /**
     * Request termination. Implementations must make this idempotent: a repeated stop for an
     * already absent or terminated resource succeeds.
     */
    void stop(JobRecord record, String reason);

    /**
     * Best-effort recovery of a launch handle when the control plane crashed after the backend
     * accepted the launch but before the handle was written. Backends with a safe ownership
     * query (ECS tags/startedBy) override this; the default is deliberately no discovery rather
     * than guessing at another tenant's resource.
     */
    default Optional<String> discoverHandle(JobRecord record) {
        return Optional.empty();
    }

    /** Convenience alias for callers that describe launching as starting. */
    default LaunchResult start(LaunchRequest request) {
        return launch(request);
    }

    /** Convenience alias for callers that describe polling as status. */
    default PollResult status(JobRecord record) {
        return poll(record);
    }

    /** Convenience alias for callers that describe stopping as cancellation. */
    default void cancel(JobRecord record, String reason) {
        stop(record, reason);
    }

    /** Non-secret launch inputs. The plan itself carries secret references only, never values. */
    record LaunchRequest(
            String runId,
            String jobId,
            String planBucket,
            String planKey,
            String statusBucket,
            String logGroupName,
            ExecutionPlan plan) {

        public LaunchRequest {
            runId = required(runId, "runId");
            jobId = required(jobId, "jobId");
            planBucket = required(planBucket, "planBucket");
            planKey = required(planKey, "planKey");
            statusBucket = required(statusBucket, "statusBucket");
            plan = Objects.requireNonNull(plan, "plan");
        }

        public String planUri() {
            return "s3://" + planBucket + "/" + planKey;
        }

        public String statusKey() {
            return RunnerPaths.statusKeyFromPlanKey(planKey, runId, jobId);
        }

        private static String required(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " must not be blank");
            }
            return value;
        }
    }

    /** A durable backend handle and the worker's log destination. */
    record LaunchResult(
            String backendHandle,
            String logGroupName,
            String logStreamName,
            String endpoint) {

        public LaunchResult {
            backendHandle = required(backendHandle, "backendHandle");
        }

        public LaunchResult(String backendHandle, String logGroupName, String logStreamName) {
            this(backendHandle, logGroupName, logStreamName, null);
        }

        private static String required(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " must not be blank");
            }
            return value;
        }
    }

    /** Backend state translated into the runner's lifecycle vocabulary. */
    record PollResult(
            RunState state,
            String backendState,
            Integer exitCode,
            String reason) {

        public PollResult {
            state = Objects.requireNonNull(state, "state");
        }

        public boolean terminal() {
            return state.terminal();
        }

        public static PollResult starting(String backendState) {
            return new PollResult(RunState.STARTING, backendState, null, null);
        }

        public static PollResult running(String backendState) {
            return new PollResult(RunState.RUNNING, backendState, null, null);
        }

        public static PollResult succeeded(String backendState, Integer exitCode) {
            return new PollResult(RunState.SUCCEEDED, backendState, exitCode, null);
        }

        public static PollResult failed(String backendState, Integer exitCode, String reason) {
            return new PollResult(RunState.FAILED, backendState, exitCode, reason);
        }
    }
}