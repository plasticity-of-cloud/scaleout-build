/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Best-effort lookup of the digest produced by a Docker job's own build/push commands. */
public final class DockerImageInspector {

    private DockerImageInspector() {
    }

    public static String inspect(ExecutionPlan.Docker docker, Path workingDirectory,
            Map<String, String> environment) {
        if (docker == null || !docker.required() || docker.repository() == null
                || docker.repository().isBlank()) {
            return null;
        }
        String tag = docker.imageTag() == null || docker.imageTag().isBlank()
                ? "latest" : docker.imageTag();
        String image = docker.repository() + ":" + tag;
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("docker", "image", "inspect", "--format",
                    "{{if .RepoDigests}}{{index .RepoDigests 0}}{{end}}", image);
            builder.directory(workingDirectory.toFile());
            builder.redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            env.clear();
            env.putAll(environment);
            process = builder.start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8).trim();
            if (output.isEmpty()) {
                return null;
            }
            int newline = output.indexOf('\n');
            return newline >= 0 ? output.substring(0, newline).trim() : output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            WorkerLog.warn("Could not determine Docker image digest: " + e.getMessage());
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}