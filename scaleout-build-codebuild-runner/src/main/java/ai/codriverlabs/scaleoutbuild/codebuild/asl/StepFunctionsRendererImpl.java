/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.asl;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Renders the fixed Standard workflow used to run one job.
 *
 * <p>The renderer signature intentionally has no plan parameter, so the state-machine-level
 * timeout is a fixed upper bound. The per-run timeout is also carried in the execution input
 * ({@code timeoutSeconds}) so the dispatcher/worker can enforce the plan's own timeout; a plan
 * timeout is never allowed to leave backend compute running.
 */
public final class StepFunctionsRendererImpl implements StepFunctionsRenderer {

    /** Poll interval from the design: short enough to be useful, long enough to bound history. */
    static final int WAIT_SECONDS = 15;

    /** Fixed upper bound; the reaper remains the authoritative orphan-cleanup mechanism. */
    static final int MAX_TIMEOUT_SECONDS = 24 * 60 * 60;

    private static final String[] TERMINAL_STATUSES =
            {"SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED", "TIMED_OUT", "NOT_FOUND"};

    private final ObjectMapper mapper;

    public StepFunctionsRendererImpl() {
        this.mapper = Json.jsonMapper();
    }

    @Override
    public String render(
            String startJobFunctionArn,
            String checkJobFunctionArn,
            String cancelJobFunctionArn) {
        requireArn(startJobFunctionArn, "startJobFunctionArn");
        requireArn(checkJobFunctionArn, "checkJobFunctionArn");
        requireArn(cancelJobFunctionArn, "cancelJobFunctionArn");

        ObjectNode root = mapper.createObjectNode();
        root.put("Comment", "CodeBuild-compatible runner: one job, one backend, terminal status");
        root.put("StartAt", "StartJob");
        root.put("TimeoutSeconds", MAX_TIMEOUT_SECONDS);
        root.put("Version", "1.0");
        ObjectNode states = root.putObject("States");

        ObjectNode startJob = states.putObject("StartJob");
        startJob.put("Type", "Task");
        startJob.put("Resource", startJobFunctionArn);
        startJob.put("ResultPath", "$.start");
        startJob.put("Next", "Wait");
        addRetry(startJob);
        addCatch(startJob, "$.error", "CancelJob");

        ObjectNode wait = states.putObject("Wait");
        wait.put("Type", "Wait");
        wait.put("Seconds", WAIT_SECONDS);
        wait.put("Next", "CheckJob");

        ObjectNode checkJob = states.putObject("CheckJob");
        checkJob.put("Type", "Task");
        checkJob.put("Resource", checkJobFunctionArn);
        checkJob.put("ResultPath", "$.check");
        checkJob.put("Next", "JobState");
        addRetry(checkJob);
        addCatch(checkJob, "$.error", "CancelJob");

        ObjectNode jobState = states.putObject("JobState");
        jobState.put("Type", "Choice");
        ArrayNode jobChoices = jobState.putArray("Choices");
        for (String status : TERMINAL_STATUSES) {
            ObjectNode choice = jobChoices.addObject();
            choice.put("Variable", "$.check.status");
            choice.put("StringEquals", status);
            choice.put("Next", "CollectResult");
        }
        jobState.put("Default", "Wait");

        ObjectNode collectResult = states.putObject("CollectResult");
        collectResult.put("Type", "Pass");
        collectResult.put("Next", "TerminalState");

        ObjectNode terminalState = states.putObject("TerminalState");
        terminalState.put("Type", "Choice");
        ArrayNode terminalChoices = terminalState.putArray("Choices");
        ObjectNode succeeded = terminalChoices.addObject();
        succeeded.put("Variable", "$.check.status");
        succeeded.put("StringEquals", "SUCCEEDED");
        succeeded.put("Next", "Succeed");
        terminalState.put("Default", "Fail");

        ObjectNode succeed = states.putObject("Succeed");
        succeed.put("Type", "Succeed");

        ObjectNode fail = states.putObject("Fail");
        fail.put("Type", "Fail");
        fail.put("Error", "RunnerJobFailed");
        fail.put("Cause", "The runner job reached a terminal failure state.");

        ObjectNode cancelJob = states.putObject("CancelJob");
        cancelJob.put("Type", "Task");
        cancelJob.put("Resource", cancelJobFunctionArn);
        cancelJob.put("ResultPath", "$.cancellation");
        cancelJob.put("Next", "CancellationState");
        addRetry(cancelJob);
        addCatch(cancelJob, "$.cancellationError", "Fail");

        ObjectNode cancellationState = states.putObject("CancellationState");
        cancellationState.put("Type", "Choice");
        ArrayNode cancellationChoices = cancellationState.putArray("Choices");
        ObjectNode workerWon = cancellationChoices.addObject();
        workerWon.put("Variable", "$.cancellation.status");
        workerWon.put("StringEquals", "SUCCEEDED");
        workerWon.put("Next", "Succeed");
        cancellationState.put("Default", "Fail");

        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to render Step Functions definition", e);
        }
    }

    private static void addRetry(ObjectNode state) {
        ArrayNode retry = state.putArray("Retry");
        ObjectNode lambdaErrors = retry.addObject();
        ArrayNode errorEquals = lambdaErrors.putArray("ErrorEquals");
        errorEquals.add("Lambda.ServiceException");
        errorEquals.add("Lambda.AWSLambdaException");
        errorEquals.add("Lambda.SdkClientException");
        errorEquals.add("Lambda.TooManyRequestsException");
        lambdaErrors.put("IntervalSeconds", 2);
        lambdaErrors.put("MaxAttempts", 3);
        lambdaErrors.put("BackoffRate", 2.0);

        // Application errors from S3/DynamoDB/ECS are also often transient. Retry a bounded
        // number of times before the Catch path asks the backend to stop the job.
        ObjectNode allErrors = retry.addObject();
        allErrors.putArray("ErrorEquals").add("States.ALL");
        allErrors.put("IntervalSeconds", 2);
        allErrors.put("MaxAttempts", 2);
        allErrors.put("BackoffRate", 2.0);
    }

    private static void addCatch(
            ObjectNode state, String resultPath, String nextState) {
        ArrayNode catches = state.putArray("Catch");
        ObjectNode catcher = catches.addObject();
        catcher.putArray("ErrorEquals").add("States.ALL");
        catcher.put("ResultPath", resultPath);
        catcher.put("Next", nextState);
    }

    private static void requireArn(String arn, String name) {
        if (arn == null || arn.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }
}