/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.Backend;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.AssignPublicIp;
import software.amazon.awssdk.services.ecs.model.AwsVpcConfiguration;
import software.amazon.awssdk.services.ecs.model.Container;
import software.amazon.awssdk.services.ecs.model.ContainerOverride;
import software.amazon.awssdk.services.ecs.model.DescribeTasksRequest;
import software.amazon.awssdk.services.ecs.model.DescribeTasksResponse;
import software.amazon.awssdk.services.ecs.model.EcsException;
import software.amazon.awssdk.services.ecs.model.Failure;
import software.amazon.awssdk.services.ecs.model.KeyValuePair;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.ListTasksRequest;
import software.amazon.awssdk.services.ecs.model.ListTasksResponse;
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration;
import software.amazon.awssdk.services.ecs.model.RunTaskRequest;
import software.amazon.awssdk.services.ecs.model.RunTaskResponse;
import software.amazon.awssdk.services.ecs.model.StopTaskRequest;
import software.amazon.awssdk.services.ecs.model.Tag;
import software.amazon.awssdk.services.ecs.model.Task;
import software.amazon.awssdk.services.ecs.model.TaskField;
import software.amazon.awssdk.services.ecs.model.TaskOverride;

/**
 * Runs one job as one ECS Fargate task.
 *
 * <p>The task definition supplies image, CPU, memory, logging, and the long-lived roles. Per-run
 * values are passed as container environment overrides only. Plaintext buildspec variables are
 * safe to pass here; parameter-store and secrets-manager entries are deliberately resolved by the
 * worker from the plan's references, so secret values never enter an ECS request or a run record.
 */
public final class FargateJobBackend implements JobBackend {

    static final String RUNNER_TAG = "scaleout:runner";
    static final String RUN_ID_TAG = "scaleout:runId";
    static final String JOB_ID_TAG = "scaleout:jobId";

    private final EcsClient ecs;
    private final RuntimeConfig config;
    private final RunnerTaskDefinitionRegistrar taskDefinitions;

    public FargateJobBackend(EcsClient ecs, RuntimeConfig config) {
        if (ecs == null) {
            throw new IllegalArgumentException("ecs");
        }
        if (config == null) {
            throw new IllegalArgumentException("config");
        }
        this.ecs = ecs;
        this.config = config;
        this.taskDefinitions = new RunnerTaskDefinitionRegistrar(ecs, config);
    }

    public FargateJobBackend(EcsClient ecs) {
        this(ecs, RuntimeConfig.fromEnvironment());
    }

    @Override
    public Backend backend() {
        return Backend.FARGATE;
    }

    @Override
    public LaunchResult launch(LaunchRequest request) {
        if (request.plan().backend() != Backend.FARGATE) {
            throw new JobBackendException("Fargate backend cannot run plan for "
                    + request.plan().backend());
        }
        String clusterArn = config.requireClusterArn();
        String logGroupName = logGroup(request);
        String taskDefinition = taskDefinitions.taskDefinitionFor(request.plan(), logGroupName);
        List<String> subnets = config.requireSubnets();

        Map<String, String> environment = launchEnvironment(request);
        List<KeyValuePair> overrides = new ArrayList<>(environment.size());
        environment.forEach((name, value) -> overrides.add(
                KeyValuePair.builder().name(name).value(value).build()));

        TaskOverride.Builder taskOverride = TaskOverride.builder()
                .containerOverrides(ContainerOverride.builder()
                        .name(config.containerName())
                        .environment(overrides)
                        .build());
        if (hasText(config.taskRoleArn())) {
            taskOverride.taskRoleArn(config.taskRoleArn());
        }
        if (hasText(config.executionRoleArn())) {
            taskOverride.executionRoleArn(config.executionRoleArn());
        }

        AwsVpcConfiguration.Builder vpc = AwsVpcConfiguration.builder()
                .subnets(subnets)
                .assignPublicIp(config.assignPublicIp()
                        ? AssignPublicIp.ENABLED : AssignPublicIp.DISABLED);
        if (!config.securityGroups().isEmpty()) {
            vpc.securityGroups(config.securityGroups());
        }

        String token = clientToken(request);
        try {
            RunTaskResponse response = ecs.runTask(RunTaskRequest.builder()
                    .cluster(clusterArn)
                    .taskDefinition(taskDefinition)
                    .launchType(LaunchType.FARGATE)
                    .count(1)
                    .clientToken(token)
                    .startedBy(startedBy(request.runId(), request.jobId()))
                    .networkConfiguration(NetworkConfiguration.builder()
                            .awsvpcConfiguration(vpc.build())
                            .build())
                    .overrides(taskOverride.build())
                    .tags(
                            Tag.builder().key(RUN_ID_TAG).value(request.runId()).build(),
                            Tag.builder().key(JOB_ID_TAG).value(request.jobId()).build(),
                            Tag.builder().key(RUNNER_TAG).value("codebuild-compatible").build())
                    .build());
            if (response.tasks().isEmpty()) {
                throw new JobBackendException("ECS RunTask returned no task: "
                        + failures(response.failures()));
            }
            Task task = response.tasks().get(0);
            String taskArn = task.taskArn();
            if (!hasText(taskArn)) {
                throw new JobBackendException("ECS RunTask returned a task without an ARN");
            }
            return new LaunchResult(taskArn,
                    logGroupName, logStream(taskArn));
        } catch (JobBackendException e) {
            throw e;
        } catch (SdkException e) {
            throw new JobBackendException("ECS RunTask failed: " + e.getMessage(), e);
        }
    }

    @Override
    public PollResult poll(JobRecord record) {
        if (!hasText(record.backendHandle())) {
            return PollResult.failed("NO_HANDLE", null,
                    "Fargate record has no task ARN");
        }
        DescribeTasksResponse response;
        try {
            response = ecs.describeTasks(DescribeTasksRequest.builder()
                    .cluster(config.requireClusterArn())
                    .tasks(record.backendHandle())
                    .build());
        } catch (SdkException e) {
            throw new JobBackendException("ECS DescribeTasks failed: " + e.getMessage(), e);
        }
        if (response.tasks().isEmpty()) {
            return PollResult.failed(failureState(response.failures()), null,
                    "ECS task not found: " + failures(response.failures()));
        }
        Task task = response.tasks().get(0);
        String lastStatus = task.lastStatus() == null ? "UNKNOWN" : task.lastStatus();
        String normalized = lastStatus.toUpperCase();
        if ("STOPPED".equals(normalized)) {
            Integer exitCode = workerExitCode(task);
            if (exitCode != null && exitCode == 0) {
                return PollResult.succeeded(lastStatus, exitCode);
            }
            String reason = "Fargate task stopped";
            if (hasText(task.stoppedReason())) {
                reason += ": " + task.stoppedReason();
            }
            if (exitCode == null) {
                reason += "; worker exit code unavailable";
            }
            return PollResult.failed(lastStatus, exitCode, reason);
        }
        if ("PENDING".equals(normalized) || "PROVISIONING".equals(normalized)
                || "ACTIVATING".equals(normalized)) {
            return PollResult.starting(lastStatus);
        }
        if ("DEPROVISIONING".equals(normalized) || "STOPPING".equals(normalized)) {
            return PollResult.running(lastStatus);
        }
        return PollResult.running(lastStatus);
    }

    @Override
    public Optional<String> discoverHandle(JobRecord record) {
        if (!hasText(record.runId()) || !hasText(record.jobId())) {
            return Optional.empty();
        }
        String clusterArn = config.requireClusterArn();
        String expectedStartedBy = startedBy(record.runId(), record.jobId());
        try {
            ListTasksResponse listed = ecs.listTasks(ListTasksRequest.builder()
                    .cluster(clusterArn)
                    .startedBy(expectedStartedBy)
                    .launchType(LaunchType.FARGATE)
                    .build());
            for (String taskArn : listed.taskArns()) {
                DescribeTasksResponse described = ecs.describeTasks(
                        DescribeTasksRequest.builder()
                                .cluster(clusterArn)
                                .tasks(taskArn)
                                .include(TaskField.TAGS)
                                .build());
                for (Task task : described.tasks()) {
                    if (ownedBy(task, record) || expectedStartedBy.equals(task.startedBy())) {
                        return Optional.of(task.taskArn());
                    }
                }
            }
            return Optional.empty();
        } catch (SdkException e) {
            throw new JobBackendException("ECS task discovery failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void stop(JobRecord record, String reason) {
        if (!hasText(record.backendHandle())) {
            return;
        }
        try {
            ecs.stopTask(StopTaskRequest.builder()
                    .cluster(config.requireClusterArn())
                    .task(record.backendHandle())
                    .reason(truncate(hasText(reason) ? reason : "Stopped by runner", 255))
                    .build());
        } catch (EcsException e) {
            if (isAlreadyStopped(e)) {
                return;
            }
            throw new JobBackendException("ECS StopTask failed: " + e.getMessage(), e);
        } catch (SdkException e) {
            throw new JobBackendException("ECS StopTask failed: " + e.getMessage(), e);
        }
    }

    private Map<String, String> launchEnvironment(LaunchRequest request) {
        ExecutionPlan plan = request.plan();
        Map<String, String> environment = new LinkedHashMap<>();
        if (plan.environment() != null) {
            plan.environment().variables().forEach((key, value) -> {
                if (key != null && !key.isBlank()) {
                    environment.put(key, value == null ? "" : value);
                }
            });
        }

        // Runner-owned values are written last so a buildspec variable cannot redirect the
        // worker to a caller-selected plan, status location, or log group.
        environment.put("SCALEOUT_RUNNER_PLAN_BUCKET", request.planBucket());
        environment.put("SCALEOUT_RUNNER_PLAN_KEY", request.planKey());
        environment.put("SCALEOUT_RUNNER_PLAN_S3_URI", request.planUri());
        environment.put("SCALEOUT_RUNNER_PLAN_URI", request.planUri());
        environment.put("SCALEOUT_RUNNER_PLAN", request.planUri());
        environment.put("SCALEOUT_RUNNER_RUN_ID", request.runId());
        environment.put("SCALEOUT_RUNNER_JOB_ID", request.jobId());
        environment.put("SCALEOUT_RUNNER_STATUS_BUCKET", request.statusBucket());
        environment.put("SCALEOUT_RUNNER_STATUS_KEY", request.statusKey());
        environment.put("CODEBUILD_BUILD_ID", request.runId());
        if (plan.workspace() != null) {
            if (hasText(plan.workspace().bucket())) {
                environment.put("SCALEOUT_RUNNER_WORKSPACE_BUCKET", plan.workspace().bucket());
            }
            if (hasText(plan.workspace().prefix())) {
                environment.put("SCALEOUT_RUNNER_WORKSPACE_PREFIX", plan.workspace().prefix());
            }
        }
        if (hasText(request.logGroupName())) {
            environment.put("SCALEOUT_RUNNER_LOG_GROUP_NAME", request.logGroupName());
        }
        if (hasText(config.taskRoleArn())) {
            environment.put("SCALEOUT_RUNNER_TASK_ROLE_ARN", config.taskRoleArn());
        }
        if (hasText(config.executionRoleArn())) {
            environment.put("SCALEOUT_RUNNER_EXECUTION_ROLE_ARN", config.executionRoleArn());
        }
        return environment;
    }

    private String logGroup(LaunchRequest request) {
        if (hasText(request.logGroupName())) {
            return request.logGroupName();
        }
        if (hasText(config.logGroupName())) {
            return config.logGroupName();
        }
        return request.plan().logGroupName();
    }

    private String logStream(String taskArn) {
        String taskId = taskArn;
        int slash = taskId.lastIndexOf('/');
        if (slash >= 0) {
            taskId = taskId.substring(slash + 1);
        }
        return "worker/" + config.containerName() + "/" + taskId;
    }

    private static Integer workerExitCode(Task task) {
        Integer fallback = null;
        for (Container container : task.containers()) {
            if (container.exitCode() == null) {
                continue;
            }
            if ("runner".equals(container.name()) || container.name() == null) {
                return container.exitCode();
            }
            fallback = container.exitCode();
        }
        return fallback;
    }

    private static String failureState(List<Failure> failures) {
        return failures.isEmpty() ? "NOT_FOUND" : failures.get(0).reason();
    }

    private static String failures(List<Failure> failures) {
        if (failures.isEmpty()) {
            return "unknown ECS failure";
        }
        List<String> descriptions = new ArrayList<>(failures.size());
        for (Failure failure : failures) {
            StringBuilder description = new StringBuilder();
            if (hasText(failure.arn())) {
                description.append(failure.arn()).append(' ');
            }
            if (hasText(failure.reason())) {
                description.append(failure.reason());
            }
            if (hasText(failure.detail())) {
                description.append(" (").append(failure.detail()).append(')');
            }
            descriptions.add(description.toString().trim());
        }
        return String.join(", ", descriptions);
    }

    private static boolean ownedBy(Task task, JobRecord record) {
        boolean runMatches = false;
        boolean jobMatches = false;
        for (Tag tag : task.tags()) {
            if (RUN_ID_TAG.equals(tag.key()) && record.runId().equals(tag.value())) {
                runMatches = true;
            }
            if (JOB_ID_TAG.equals(tag.key()) && record.jobId().equals(tag.value())) {
                jobMatches = true;
            }
        }
        return runMatches && jobMatches;
    }

    private static String startedBy(String runId, String jobId) {
        String source = runId + "\u0000" + jobId;
        String hash = sha256(source).substring(0, 24);
        return "scb-" + hash;
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String clientToken(LaunchRequest request) {
        String source = request.runId() + "\u0000" + request.jobId();
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static boolean isAlreadyStopped(EcsException error) {
        String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase();
        return error.statusCode() == 404
                || message.contains("task not found")
                || message.contains("task was not found")
                || message.contains("already stopped")
                || message.contains("not running")
                || message.contains("not in a state")
                || message.contains("not in a valid state")
                || message.contains("already terminated");
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}