/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Deployment-owned runtime configuration.
 *
 * <p>None of these values come from a buildspec or a caller. In particular the bucket, cluster,
 * task definition, roles, and MicroVM image are deployment boundaries, not per-run options.
 */
public record RuntimeConfig(
        String tableName,
        String bucket,
        String logGroupName,
        String clusterArn,
        String taskDefinition,
        List<String> subnets,
        List<String> securityGroups,
        String microvmImageArn,
        String microvmImageVersion,
        String microvmExecutionRoleArn,
        String microvmVpcEgressConnectorArn,
        String taskRoleArn,
        String executionRoleArn,
        String containerName,
        boolean assignPublicIp,
        Duration heartbeatTimeout,
        Duration cleanupGrace,
        int defaultTimeoutMinutes) {

    public static final String ENV_TABLE = "SCALEOUT_RUNNER_TABLE";
    public static final String ENV_BUCKET = "SCALEOUT_RUNNER_BUCKET";
    public static final String ENV_LOG_GROUP = "SCALEOUT_RUNNER_LOG_GROUP";
    public static final String ENV_CLUSTER_ARN = "SCALEOUT_RUNNER_CLUSTER_ARN";
    public static final String ENV_TASK_DEFINITION = "SCALEOUT_RUNNER_TASK_DEFINITION";
    public static final String ENV_SUBNETS = "SCALEOUT_RUNNER_SUBNETS";
    public static final String ENV_SECURITY_GROUPS = "SCALEOUT_RUNNER_SECURITY_GROUPS";
    public static final String ENV_MICROVM_IMAGE_ARN = "SCALEOUT_RUNNER_MICROVM_IMAGE_ARN";
    public static final String ENV_MICROVM_IMAGE_VERSION = "SCALEOUT_RUNNER_MICROVM_IMAGE_VERSION";
    public static final String ENV_MICROVM_EXECUTION_ROLE_ARN =
            "SCALEOUT_RUNNER_MICROVM_EXECUTION_ROLE_ARN";
    public static final String ENV_MICROVM_VPC_EGRESS_CONNECTOR_ARN =
            "SCALEOUT_RUNNER_MICROVM_VPC_EGRESS_CONNECTOR_ARN";
    public static final String ENV_TASK_ROLE_ARN = "SCALEOUT_RUNNER_TASK_ROLE_ARN";
    public static final String ENV_EXECUTION_ROLE_ARN = "SCALEOUT_RUNNER_EXECUTION_ROLE_ARN";

    public static final String DEFAULT_CONTAINER_NAME = "runner";
    public static final Duration DEFAULT_HEARTBEAT_TIMEOUT = Duration.ofMinutes(30);
    public static final Duration DEFAULT_CLEANUP_GRACE = Duration.ofMinutes(10);
    public static final int DEFAULT_TIMEOUT_MINUTES = 60;
    public static final long TERMINAL_RECORD_TTL_DAYS = 14;

    public RuntimeConfig {
        subnets = subnets == null ? List.of() : List.copyOf(subnets);
        securityGroups = securityGroups == null ? List.of() : List.copyOf(securityGroups);
        containerName = isBlank(containerName) ? DEFAULT_CONTAINER_NAME : containerName.trim();
        heartbeatTimeout = heartbeatTimeout == null || heartbeatTimeout.isNegative()
                ? DEFAULT_HEARTBEAT_TIMEOUT : heartbeatTimeout;
        cleanupGrace = cleanupGrace == null || cleanupGrace.isNegative()
                ? DEFAULT_CLEANUP_GRACE : cleanupGrace;
        defaultTimeoutMinutes = defaultTimeoutMinutes <= 0
                ? DEFAULT_TIMEOUT_MINUTES : defaultTimeoutMinutes;
    }

    public static RuntimeConfig fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    public static RuntimeConfig fromEnvironment(Map<String, String> env) {
        return new RuntimeConfig(
                value(env, ENV_TABLE),
                value(env, ENV_BUCKET),
                value(env, ENV_LOG_GROUP),
                value(env, ENV_CLUSTER_ARN),
                value(env, ENV_TASK_DEFINITION),
                listValue(env, ENV_SUBNETS),
                listValue(env, ENV_SECURITY_GROUPS),
                value(env, ENV_MICROVM_IMAGE_ARN),
                value(env, ENV_MICROVM_IMAGE_VERSION),
                value(env, ENV_MICROVM_EXECUTION_ROLE_ARN),
                value(env, ENV_MICROVM_VPC_EGRESS_CONNECTOR_ARN),
                value(env, ENV_TASK_ROLE_ARN),
                value(env, ENV_EXECUTION_ROLE_ARN),
                value(env, "SCALEOUT_RUNNER_CONTAINER_NAME"),
                booleanValue(env, "SCALEOUT_RUNNER_ASSIGN_PUBLIC_IP", true),
                Duration.ofSeconds(longValue(env, "SCALEOUT_RUNNER_HEARTBEAT_TIMEOUT_SECONDS",
                        DEFAULT_HEARTBEAT_TIMEOUT.toSeconds())),
                Duration.ofSeconds(longValue(env, "SCALEOUT_RUNNER_CLEANUP_GRACE_SECONDS",
                        DEFAULT_CLEANUP_GRACE.toSeconds())),
                intValue(env, "SCALEOUT_RUNNER_DEFAULT_TIMEOUT_MINUTES", DEFAULT_TIMEOUT_MINUTES));
    }

    public String requireTableName() {
        return require(tableName, ENV_TABLE);
    }

    public String requireBucket() {
        return require(bucket, ENV_BUCKET);
    }

    public String requireLogGroupName() {
        return require(logGroupName, ENV_LOG_GROUP);
    }

    public String requireClusterArn() {
        return require(clusterArn, ENV_CLUSTER_ARN);
    }

    public String requireTaskDefinition() {
        return require(taskDefinition, ENV_TASK_DEFINITION);
    }

    public List<String> requireSubnets() {
        if (subnets.isEmpty()) {
            throw new RunnerConfigurationException(ENV_SUBNETS + " must not be blank");
        }
        return subnets;
    }

    public String requireMicrovmImageArn() {
        return require(microvmImageArn, ENV_MICROVM_IMAGE_ARN);
    }

    public String requireMicrovmImageVersion() {
        return require(microvmImageVersion, ENV_MICROVM_IMAGE_VERSION);
    }

    public String requireMicrovmExecutionRoleArn() {
        return require(microvmExecutionRoleArn, ENV_MICROVM_EXECUTION_ROLE_ARN);
    }

    public String requireTaskRoleArn() {
        return require(taskRoleArn, ENV_TASK_ROLE_ARN);
    }

    public String requireExecutionRoleArn() {
        return require(executionRoleArn, ENV_EXECUTION_ROLE_ARN);
    }

    public String statusBucketOr(String fallback) {
        return isBlank(bucket) ? fallback : bucket;
    }

    private static String require(String value, String name) {
        if (isBlank(value)) {
            throw new RunnerConfigurationException(name + " must not be blank");
        }
        return value;
    }

    private static String value(Map<String, String> env, String name) {
        String value = env.get(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static List<String> listValue(Map<String, String> env, String name) {
        String value = value(env, name);
        if (value == null) {
            return List.of();
        }
        return Arrays.stream(value.split("[,\\n]"))
                .map(String::trim)
                .filter(part -> !part.isEmpty())
                .toList();
    }

    private static boolean booleanValue(Map<String, String> env, String name, boolean fallback) {
        String value = value(env, name);
        return value == null ? fallback : Boolean.parseBoolean(value);
    }

    private static int intValue(Map<String, String> env, String name, int fallback) {
        String value = value(env, name);
        if (value == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long longValue(Map<String, String> env, String name, long fallback) {
        String value = value(env, name);
        if (value == null) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed >= 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}