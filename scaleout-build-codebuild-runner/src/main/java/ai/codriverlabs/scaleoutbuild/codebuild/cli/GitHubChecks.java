/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.PhaseResult;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.RunnerConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * Minimal GitHub Checks adapter used by {@code run}. It is deliberately best-effort: a missing
 * token/repository/SHA disables the check with a warning and never fails the build.
 */
final class GitHubChecks {

    record CheckHandle(long id, String name) {
    }

    private final String checkName;
    private final String token;
    private final String repository;
    private final String headSha;
    private final String logUrl;
    private final HttpClient http;
    private final ObjectMapper mapper = Json.jsonMapper();

    private GitHubChecks(
            String checkName,
            String token,
            String repository,
            String headSha,
            String logUrl) {
        this.checkName = checkName;
        this.token = token;
        this.repository = repository;
        this.headSha = headSha;
        this.logUrl = logUrl;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    static GitHubChecks from(RunnerConfig runnerConfig, String region, String logGroupName) {
        if (runnerConfig == null || runnerConfig.github() == null) {
            return null;
        }
        RunnerConfig.GitHub github = runnerConfig.github();
        String checkName = github.checkName() == null || github.checkName().isBlank()
                ? "scaleout-codebuild"
                : github.checkName();
        String tokenVariable = github.tokenEnvironmentVariable() == null
                || github.tokenEnvironmentVariable().isBlank()
                ? "GITHUB_TOKEN"
                : github.tokenEnvironmentVariable();
        String token = System.getenv(tokenVariable);
        String repository = firstNonBlank(github.repository(), System.getenv("GITHUB_REPOSITORY"));
        String headSha = System.getenv("GITHUB_SHA");
        String logUrl = CliSupport.logUrl(region, logGroupName);

        if (token == null || token.isBlank()
                || repository == null || repository.isBlank()
                || headSha == null || headSha.isBlank()) {
            System.err.println("warning: GitHub check is configured but " + tokenVariable
                    + ", GITHUB_REPOSITORY and GITHUB_SHA must all be available; skipping check");
            return null;
        }
        return new GitHubChecks(checkName, token, repository, headSha, logUrl);
    }

    CheckHandle create(String runId, String backend, String sourceSha256) {
        ObjectNode body = mapper.createObjectNode();
        body.put("name", checkName);
        body.put("head_sha", headSha);
        body.put("status", "in_progress");
        body.put("external_id", runId);
        body.put("started_at", Instant.now().toString());
        ObjectNode output = body.putObject("output");
        output.put("title", "scaleout-codebuild: " + backend);
        output.put("summary", "Run `" + runId + "` started on **" + backend + "**.\n\n"
                + "Source SHA-256: `" + sourceSha256 + "`" + logLink());

        JsonNode response = send("POST", checksUrl(), body);
        if (response == null) {
            return null;
        }
        long id = response.path("id").asLong(-1);
        if (id < 0) {
            System.err.println("warning: GitHub check response did not contain an id; skipping updates");
            return null;
        }
        return new CheckHandle(id, checkName);
    }

    void complete(
            CheckHandle handle,
            String conclusion,
            String runId,
            String backend,
            JobStatus jobStatus) {
        if (handle == null) {
            return;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("status", "completed");
        body.put("conclusion", conclusion);
        body.put("completed_at", Instant.now().toString());
        ObjectNode output = body.putObject("output");
        output.put("title", "scaleout-codebuild: " + conclusion);
        StringBuilder summary = new StringBuilder()
                .append("Run `").append(runId).append("` on **").append(backend)
                .append("** finished with **").append(conclusion).append("**.\n");
        if (jobStatus != null) {
            summary.append("\n| Phase | Status | Exit | Duration (ms) |\n");
            summary.append("|---|---|---|---|\n");
            for (PhaseResult phase : jobStatus.phases()) {
                summary.append("| ").append(phase.name())
                        .append(" | ").append(phase.status())
                        .append(" | ").append(phase.exitCode())
                        .append(" | ").append(phase.durationMillis())
                        .append(" |\n");
            }
            if (jobStatus.failureReason() != null && !jobStatus.failureReason().isBlank()) {
                summary.append("\nFailure: ").append(jobStatus.failureReason()).append('\n');
            }
        }
        summary.append(logLink());
        output.put("summary", summary.toString());

        send("PATCH", checksUrl() + "/" + handle.id(), body);
    }

    private String checksUrl() {
        return "https://api.github.com/repos/" + repository + "/check-runs";
    }

    private String logLink() {
        return logUrl == null ? "" : "\n\n[CloudWatch logs](" + logUrl + ")";
    }

    private JsonNode send(String method, String url, ObjectNode body) {
        try {
            String json = mapper.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "scaleout-build-codebuild-runner")
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(
                            json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                System.err.println("warning: GitHub check " + method + " failed with HTTP "
                        + response.statusCode() + ": " + response.body());
                return null;
            }
            return mapper.readTree(response.body());
        } catch (Exception e) {
            System.err.println("warning: GitHub check update failed: " + e.getMessage());
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }
}