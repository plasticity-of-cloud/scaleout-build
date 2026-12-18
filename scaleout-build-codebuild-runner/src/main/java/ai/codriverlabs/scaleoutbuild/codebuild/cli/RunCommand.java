/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.CompilationResult;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.CompileContext;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.PlanCompilerImpl;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.RunnerConfig;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationDiagnostic;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionRequest;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.SfnException;
import software.amazon.awssdk.services.sfn.model.StartExecutionRequest;
import software.amazon.awssdk.services.sfn.model.StartExecutionResponse;

/**
 * {@code scaleout-codebuild run} — uploads the source/plan and starts the state machine.
 *
 * <p>Validation is completed before the first AWS call. Secret values are never uploaded; the plan
 * contains only SSM/Secrets Manager references, which the worker resolves in-account.
 */
@Command(
        name = "run",
        description = "Package source, upload the plan, and start a Step Functions execution",
        mixinStandardHelpOptions = true)
public final class RunCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = Json.jsonMapper();
    private static final long CLEANUP_GRACE_SECONDS = 300;

    @ParentCommand
    RunnerCli parent;

    @Option(names = "--project", required = true, description = "CodeBuild project JSON")
    Path project;

    @Option(names = "--buildspec", required = true, description = "buildspec YAML or JSON")
    Path buildspec;

    @Option(names = "--runner-config", required = true, description = "runner JSON")
    Path runnerConfig;

    @Option(names = "--source", required = true, description = "source directory to package")
    Path source;

    @Option(
            names = "--state-machine-arn",
            required = true,
            description = "runner state machine ARN")
    String stateMachineArn;

    @Option(
            names = "--artifact-bucket",
            description = "overrides runner artifacts.bucket for source/plan/workspace storage")
    String artifactBucket;

    @Option(
            names = "--artifact-prefix",
            description = "overrides runner artifacts.prefix (default: runs)")
    String artifactPrefix;

    @Option(names = "--wait", description = "wait for the execution to reach a terminal state")
    boolean wait;

    @Option(
            names = "--poll-seconds",
            defaultValue = "5",
            description = "poll interval when --wait is set (default: ${DEFAULT-VALUE})")
    int pollSeconds;

    @Option(
            names = "--idempotency-key",
            description = "reuses the same run and Step Functions execution name")
    String idempotencyKey;

    @Option(
            names = "--run-id",
            description = "explicit run ID (default: generated ULID)")
    String runIdOption;

    @Override
    public Integer call() {
        CliSupport.Inputs inputs = CliSupport.loadInputs(project, buildspec, runnerConfig);
        if (!inputs.validation().valid()) {
            CliSupport.printValidation(inputs.validation(), parent.rawJson);
            return CliSupport.EXIT_VALIDATION;
        }
        if (pollSeconds < 1) {
            return validationFailure("--poll-seconds", "poll interval must be at least 1 second");
        }
        if (idempotencyKey != null && !RunIds.validExecutionName(idempotencyKey)) {
            return validationFailure("--idempotency-key",
                    "must match [A-Za-z0-9-_]{1,80} so it can be a Step Functions execution name");
        }
        if (runIdOption != null && !runIdOption.matches("[A-Za-z0-9-]{1,64}")) {
            return validationFailure("--run-id",
                    "must match [A-Za-z0-9-]{1,64}");
        }
        if (!Files.isDirectory(source)) {
            throw new CliException(CliSupport.EXIT_INTERNAL,
                    "source is not a directory: " + source);
        }

        RunnerConfig runner = inputs.runnerConfig();
        String bucket = firstNonBlank(artifactBucket,
                runner == null || runner.artifacts() == null ? null : runner.artifacts().bucket());
        if (bucket == null || bucket.isBlank()) {
            return validationFailure("artifacts.bucket",
                    "an artifact bucket is required; set runner artifacts.bucket or pass "
                            + "--artifact-bucket");
        }
        String prefix = CliSupport.normalizePrefix(firstNonBlank(artifactPrefix,
                runner == null || runner.artifacts() == null ? null : runner.artifacts().prefix()));

        String runId = runIdOption != null
                ? runIdOption
                : idempotencyKey != null
                        ? RunIds.fromIdempotencyKey(idempotencyKey)
                        : RunIds.newRunId();
        String sourceKey = prefix + "/" + runId + "/source.zip";
        String planKey = prefix + "/" + runId + "/plan.json";
        String executionName = idempotencyKey == null ? runId : idempotencyKey;

        try (SourcePackager.SourcePackage sourcePackage =
                SourcePackager.pack(source, runner == null ? List.of() : runner.sourceExcludes())) {
            CompileContext context = new CompileContext(
                    runId,
                    bucket,
                    sourceKey,
                    sourcePackage.sha256(),
                    bucket,
                    prefix,
                    runner == null || runner.logs() == null ? null : runner.logs().groupName());
            CompilationResult compiled = new PlanCompilerImpl().compile(
                    inputs.project(), inputs.buildspec(), runner, context);
            if (!compiled.valid()) {
                CliSupport.printValidation(compiled.validation(), parent.rawJson);
                return CliSupport.EXIT_VALIDATION;
            }
            ExecutionPlan plan = compiled.plan();
            String storedPlanJson = CliSupport.toJson(plan, true);
            String executionInput = executionInput(
                    runId, bucket, planKey, sourcePackage.sha256(), plan);
            String regionName = AwsClients.regionName(parent.region);
            String logUrl = CliSupport.logUrl(regionName, plan.logGroupName());

            try (S3Client s3 = AwsClients.s3(parent.region);
                    SfnClient sfn = AwsClients.sfn(parent.region)) {
                String existingPlan = existingObject(s3, bucket, planKey);
                if (existingPlan != null && !existingPlan.equals(storedPlanJson)) {
                    throw new CliException(CliSupport.EXIT_VALIDATION,
                            "run ID/idempotency key '" + runId + "' was already used with "
                                    + "different source, buildspec, or configuration. Choose a "
                                    + "new key or remove --run-id.");
                }
                if (existingPlan == null || !objectExists(s3, bucket, sourceKey)) {
                    s3.putObject(
                            PutObjectRequest.builder().bucket(bucket).key(sourceKey).build(),
                            RequestBody.fromFile(sourcePackage.archive()));
                }
                if (existingPlan == null) {
                    s3.putObject(
                            PutObjectRequest.builder().bucket(bucket).key(planKey).build(),
                            RequestBody.fromBytes(storedPlanJson.getBytes(StandardCharsets.UTF_8)));
                }

                GitHubChecks checks = wait
                        ? GitHubChecks.from(runner, regionName, plan.logGroupName())
                        : null;
                GitHubChecks.CheckHandle checkHandle = checks == null
                        ? null
                        : checks.create(runId, plan.backend().value(), sourcePackage.sha256());

                String executionArn;
                try {
                    StartExecutionResponse response = sfn.startExecution(
                            StartExecutionRequest.builder()
                                    .stateMachineArn(stateMachineArn)
                                    .name(executionName)
                                    .input(executionInput)
                                    .build());
                    executionArn = response.executionArn();
                } catch (SfnException e) {
                    if (e.awsErrorDetails() == null
                            || !"ExecutionAlreadyExists".equals(
                                    e.awsErrorDetails().errorCode())) {
                        throw e;
                    }
                    // The same idempotency key already started this run. Report it rather than
                    // launching a duplicate; the S3 keys and execution input are deterministic.
                    executionArn = executionArn(stateMachineArn, executionName);
                    ObjectNode existing = baseRunJson(runId, executionArn, plan, bucket, prefix,
                            sourceKey, planKey, sourcePackage.sha256());
                    existing.put("status", "ALREADY_EXISTS");
                    System.out.println(CliSupport.toJson(existing, parent.rawJson));
                    if (!wait || executionArn == null) {
                        return CliSupport.EXIT_SUCCESS;
                    }
                    return waitForTerminal(sfn, s3, bucket, prefix, plan, executionArn,
                            checks, checkHandle, logUrl);
                }

                ObjectNode started = baseRunJson(runId, executionArn, plan, bucket, prefix,
                        sourceKey, planKey, sourcePackage.sha256());
                started.put("status", "STARTED");
                System.out.println(CliSupport.toJson(started, parent.rawJson));

                if (!wait) {
                    return CliSupport.EXIT_SUCCESS;
                }
                return waitForTerminal(sfn, s3, bucket, prefix, plan, executionArn,
                        checks, checkHandle, logUrl);
            }
        } catch (CliException e) {
            throw e;
        } catch (Exception e) {
            throw new CliException(CliSupport.EXIT_INTERNAL,
                    "run failed: " + e.getMessage(), e);
        }
    }

    private static String existingObject(S3Client s3, String bucket, String key) {
        try {
            return s3.getObjectAsBytes(
                    GetObjectRequest.builder().bucket(bucket).key(key).build())
                    .asString(StandardCharsets.UTF_8);
        } catch (NoSuchKeyException e) {
            return null;
        }
    }

    private static boolean objectExists(S3Client s3, String bucket, String key) {
        try {
            s3.headObject(b -> b.bucket(bucket).key(key));
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
    }

    private int waitForTerminal(
            SfnClient sfn,
            S3Client s3,
            String bucket,
            String prefix,
            ExecutionPlan plan,
            String executionArn,
            GitHubChecks checks,
            GitHubChecks.CheckHandle checkHandle,
            String logUrl) {
        long deadline = System.currentTimeMillis()
                + (plan.timeoutMinutes() * 60L + CLEANUP_GRACE_SECONDS + 300L) * 1000L;
        String lastStatus = null;

        while (true) {
            DescribeExecutionResponse response = sfn.describeExecution(
                    DescribeExecutionRequest.builder().executionArn(executionArn).build());
            String executionStatus = response.status().toString();
            if (!executionStatus.equals(lastStatus)) {
                System.err.println("run " + plan.runId() + ": execution " + executionStatus);
                lastStatus = executionStatus;
            }

            if (!executionStatus.equals("RUNNING") && !executionStatus.equals("PENDING")) {
                String statusKey = prefix + "/" + plan.runId() + "/status/main.json";
                JobStatus jobStatus = fetchJobStatus(s3, bucket, statusKey);
                String conclusion = conclusion(executionStatus, jobStatus);
                if (checks != null) {
                    checks.complete(checkHandle, conclusion, plan.runId(),
                            plan.backend().value(), jobStatus);
                }

                ObjectNode result = MAPPER.createObjectNode();
                result.put("runId", plan.runId());
                result.put("executionArn", executionArn);
                result.put("executionStatus", executionStatus);
                result.put("status", jobStatus == null ? executionStatus : jobStatus.status());
                if (jobStatus != null) {
                    result.set("job", MAPPER.valueToTree(jobStatus));
                }
                if (logUrl != null) {
                    result.put("logUrl", logUrl);
                }
                System.out.println(CliSupport.toJson(result, parent.rawJson));

                boolean succeeded = executionStatus.equals("SUCCEEDED")
                        && (jobStatus == null || "SUCCEEDED".equals(jobStatus.status()));
                return succeeded ? CliSupport.EXIT_SUCCESS : CliSupport.EXIT_INTERNAL;
            }

            if (System.currentTimeMillis() > deadline) {
                throw new CliException(CliSupport.EXIT_INTERNAL,
                        "timed out waiting for execution " + executionArn
                                + "; the backend job is still subject to its own timeout and the "
                                + "runner reaper");
            }
            try {
                Thread.sleep(pollSeconds * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CliException(CliSupport.EXIT_INTERNAL, "interrupted while waiting", e);
            }
        }
    }

    private JobStatus fetchJobStatus(S3Client s3, String bucket, String key) {
        try {
            byte[] bytes = s3.getObjectAsBytes(
                    GetObjectRequest.builder().bucket(bucket).key(key).build()).asByteArray();
            return MAPPER.readValue(bytes, JobStatus.class);
        } catch (NoSuchKeyException e) {
            return null;
        } catch (Exception e) {
            System.err.println("warning: could not read job status " + key + ": " + e.getMessage());
            return null;
        }
    }

    private String executionInput(
            String runId,
            String bucket,
            String planKey,
            String sourceSha256,
            ExecutionPlan plan) throws Exception {
        ObjectNode input = MAPPER.createObjectNode();
        input.put("runId", runId);
        input.put("jobId", "main");
        input.put("planBucket", bucket);
        input.put("planKey", planKey);
        input.put("sourceSha256", sourceSha256);
        input.put("timeoutSeconds", plan.timeoutMinutes() * 60L + CLEANUP_GRACE_SECONDS);
        if (idempotencyKey != null) {
            input.put("idempotencyKey", idempotencyKey);
        }
        return MAPPER.writeValueAsString(input);
    }

    private static ObjectNode baseRunJson(
            String runId,
            String executionArn,
            ExecutionPlan plan,
            String bucket,
            String prefix,
            String sourceKey,
            String planKey,
            String sourceSha256) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("runId", runId);
        node.put("jobId", "main");
        if (executionArn != null) {
            node.put("executionArn", executionArn);
        }
        node.put("backend", plan.backend().value());
        node.put("sourceBucket", bucket);
        node.put("sourceKey", sourceKey);
        node.put("sourceSha256", sourceSha256);
        node.put("planKey", planKey);
        node.put("workspacePrefix", prefix + "/" + runId + "/workspace/main");
        return node;
    }

    private static String executionArn(String stateMachineArn, String executionName) {
        String marker = ":stateMachine:";
        int index = stateMachineArn.indexOf(marker);
        if (index < 0) {
            return null;
        }
        return stateMachineArn.substring(0, index)
                + ":execution:"
                + stateMachineArn.substring(index + marker.length())
                + ":"
                + executionName;
    }

    private static String conclusion(String executionStatus, JobStatus jobStatus) {
        if (jobStatus != null && "CANCELLED".equals(jobStatus.status())) {
            return "cancelled";
        }
        return switch (executionStatus) {
            case "SUCCEEDED" -> "success";
            case "ABORTED" -> "cancelled";
            case "TIMED_OUT" -> "timed_out";
            default -> "failure";
        };
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }

    private int validationFailure(String path, String message) {
        CliSupport.printValidation(new ValidationResult(List.of(
                ValidationDiagnostic.error("INVALID_RUNNER_CONFIG", path, message))),
                parent.rawJson);
        return CliSupport.EXIT_VALIDATION;
    }
}