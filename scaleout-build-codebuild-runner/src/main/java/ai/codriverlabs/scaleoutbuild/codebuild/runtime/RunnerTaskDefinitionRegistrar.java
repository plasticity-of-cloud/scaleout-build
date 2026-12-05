/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.CPUArchitecture;
import software.amazon.awssdk.services.ecs.model.EcsException;
import software.amazon.awssdk.services.ecs.model.EphemeralStorage;
import software.amazon.awssdk.services.ecs.model.LogConfiguration;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.RegisterTaskDefinitionRequest;
import software.amazon.awssdk.services.ecs.model.RegisterTaskDefinitionResponse;
import software.amazon.awssdk.services.ecs.model.RuntimePlatform;
import software.amazon.awssdk.services.ecs.model.Tag;
import software.amazon.awssdk.services.ecs.model.TaskDefinitionField;

/**
 * Registers and reuses task definitions for runner jobs.
 *
 * <p>The deployment's static task definition remains the fallback when a plan has no image, but a
 * plan that names a runner image gets a task definition matching that image, CPU, memory, log
 * group, and architecture. A configuration-hash tag makes repeated launches reuse the same
 * revision instead of creating a new task-definition revision for every build.
 */
final class RunnerTaskDefinitionRegistrar {

    static final String FAMILY = "scaleout-codebuild-runner-job";
    static final String CONFIG_HASH_TAG = "scaleout:runnerConfigHash";
    private static final int EPHEMERAL_GIB = 50;

    private final EcsClient ecs;
    private final RuntimeConfig config;

    RunnerTaskDefinitionRegistrar(EcsClient ecs, RuntimeConfig config) {
        this.ecs = ecs;
        this.config = config;
    }

    String taskDefinitionFor(ExecutionPlan plan, String logGroupName) {
        if (plan.image() == null || plan.image().isBlank()) {
            return config.requireTaskDefinition();
        }
        String image = plan.image();
        int cpu = plan.cpu() > 0 ? plan.cpu() : 2048;
        int memory = plan.memoryMiB() > 0 ? plan.memoryMiB() : 4096;
        String architecture = plan.architecture() == null ? "x86_64" : plan.architecture();
        String logGroup = firstNonBlank(logGroupName, plan.logGroupName(),
                config.requireLogGroupName());
        String hash = sha256(String.join("\n",
                "image=" + image,
                "cpu=" + cpu,
                "memory=" + memory,
                "arch=" + architecture,
                "logGroup=" + logGroup,
                "executionRole=" + config.requireExecutionRoleArn(),
                "taskRole=" + config.requireTaskRoleArn(),
                "container=" + config.containerName()));

        String existing = findUnchanged(hash);
        if (existing != null) {
            return existing;
        }

        RegisterTaskDefinitionResponse response = ecs.registerTaskDefinition(
                RegisterTaskDefinitionRequest.builder()
                        .family(FAMILY)
                        .networkMode(NetworkMode.AWSVPC)
                        .requiresCompatibilitiesWithStrings("FARGATE")
                        .cpu(Integer.toString(cpu))
                        .memory(Integer.toString(memory))
                        .executionRoleArn(config.requireExecutionRoleArn())
                        .taskRoleArn(config.requireTaskRoleArn())
                        .runtimePlatform(RuntimePlatform.builder()
                                .cpuArchitecture(CPUArchitecture.fromValue(
                                        "arm64".equalsIgnoreCase(architecture)
                                                ? "ARM64" : "X86_64"))
                                .operatingSystemFamily("LINUX")
                                .build())
                        .ephemeralStorage(EphemeralStorage.builder()
                                .sizeInGiB(EPHEMERAL_GIB)
                                .build())
                        .containerDefinitions(ContainerDefinition.builder()
                                .name(config.containerName())
                                .image(image)
                                .essential(true)
                                .logConfiguration(LogConfiguration.builder()
                                        .logDriver("awslogs")
                                        .options(Map.of(
                                                "awslogs-group", logGroup,
                                                "awslogs-region", region(),
                                                "awslogs-stream-prefix", "worker"))
                                        .build())
                                .build())
                        .tags(Tag.builder().key(CONFIG_HASH_TAG).value(hash).build())
                        .build());
        return response.taskDefinition().taskDefinitionArn();
    }

    private String findUnchanged(String hash) {
        try {
            var response = ecs.describeTaskDefinition(builder -> builder
                    .taskDefinition(FAMILY)
                    .include(TaskDefinitionField.TAGS));
            boolean matches = response.tags().stream()
                    .anyMatch(tag -> CONFIG_HASH_TAG.equals(tag.key())
                            && hash.equals(tag.value()));
            return matches ? response.taskDefinition().taskDefinitionArn() : null;
        } catch (EcsException e) {
            return null;
        }
    }

    private String region() {
        String arn = config.requireClusterArn();
        String[] parts = arn.split(":");
        return parts.length > 3 ? parts[3] : "us-east-1";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String sha256(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
