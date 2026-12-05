/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.CompileContext;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.Buildspec;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.BuildspecParserImpl;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.CodeBuildProject;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ProjectParserImpl;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.RunnerConfig;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationDiagnostic;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Shared file loading, diagnostics, and JSON output for the CLI commands. */
final class CliSupport {

    static final int EXIT_SUCCESS = 0;
    static final int EXIT_INTERNAL = 1;
    static final int EXIT_VALIDATION = 2;

    private static final ObjectMapper MAPPER = Json.jsonMapper();

    private CliSupport() {
    }

    record Inputs(
            CodeBuildProject project,
            Buildspec buildspec,
            RunnerConfig runnerConfig,
            ValidationResult validation) {
    }

    /**
     * Loads all three documents. Content errors are validation diagnostics (exit 2); only file
     * system failures are internal errors (exit 1).
     */
    static Inputs loadInputs(Path projectPath, Path buildspecPath, Path runnerConfigPath) {
        String projectJson = readRequired(projectPath, "project");
        String buildspecYaml = readRequired(buildspecPath, "buildspec");
        String runnerJson = readRequired(runnerConfigPath, "runner config");

        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        BuildspecParserImpl buildspecParser = new BuildspecParserImpl();
        ProjectParserImpl projectParser = new ProjectParserImpl();

        CodeBuildProject project = null;
        try {
            project = projectParser.parseProject(projectJson);
        } catch (IOException e) {
            diagnostics.add(contentDiagnostic("INVALID_PROJECT", "", e));
        }

        ValidationResult buildspecValidation;
        try {
            buildspecValidation = buildspecParser.validate(buildspecYaml);
        } catch (IOException e) {
            buildspecValidation = new ValidationResult(List.of(
                    contentDiagnostic("INVALID_BUILDSPEC", "", e)));
        }
        diagnostics.addAll(buildspecValidation.diagnostics());
        Buildspec buildspec = null;
        if (buildspecValidation.valid()) {
            try {
                buildspec = buildspecParser.parse(buildspecYaml);
            } catch (IOException e) {
                diagnostics.add(contentDiagnostic("INVALID_BUILDSPEC", "", e));
            }
        }

        RunnerConfig runnerConfig = null;
        try {
            runnerConfig = projectParser.parseRunnerConfig(runnerJson);
        } catch (IOException e) {
            diagnostics.add(contentDiagnostic("INVALID_RUNNER_CONFIG", "", e));
        }

        if (project != null) {
            diagnostics.addAll(
                    projectParser.validateProjectJson(projectJson, runnerConfig).diagnostics());
        }

        diagnostics.sort(Comparator
                .comparing(ValidationDiagnostic::path)
                .thenComparing(ValidationDiagnostic::code)
                .thenComparing(ValidationDiagnostic::message));
        return new Inputs(project, buildspec, runnerConfig, new ValidationResult(diagnostics));
    }

    static CompileContext offlineContext(RunnerConfig runnerConfig) {
        String bucket = runnerConfig == null || runnerConfig.artifacts() == null
                ? null
                : runnerConfig.artifacts().bucket();
        if (bucket == null || bucket.isBlank()) {
            bucket = "local";
        }
        String prefix = runnerConfig == null || runnerConfig.artifacts() == null
                ? null
                : runnerConfig.artifacts().prefix();
        prefix = normalizePrefix(prefix);
        String logGroup = runnerConfig == null || runnerConfig.logs() == null
                ? null
                : runnerConfig.logs().groupName();
        return new CompileContext(
                "plan",
                bucket,
                prefix + "/plan/source.zip",
                "0".repeat(64),
                bucket,
                prefix,
                logGroup);
    }

    static String normalizePrefix(String prefix) {
        String value = prefix == null || prefix.isBlank() ? "runs" : prefix.trim();
        if (value.startsWith("/")) {
            throw new CliException(EXIT_VALIDATION,
                    "artifact prefix must be relative: " + prefix);
        }
        for (String segment : value.split("/")) {
            if (segment.equals("..")) {
                throw new CliException(EXIT_VALIDATION,
                        "artifact prefix must not contain '..': " + prefix);
            }
        }
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        value = value.substring(0, end);
        return value.isEmpty() ? "runs" : value;
    }

    static String readRequired(Path path, String label) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new CliException(EXIT_INTERNAL,
                    "cannot read " + label + " file " + path + ": " + e.getMessage(), e);
        }
    }

    static void writeOutput(Path output, String content) {
        try {
            Path parent = output.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(output, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new CliException(EXIT_INTERNAL,
                    "cannot write output file " + output + ": " + e.getMessage(), e);
        }
    }

    static String toJson(Object value, boolean raw) {
        try {
            if (raw) {
                return MAPPER.writeValueAsString(value);
            }
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new CliException(EXIT_INTERNAL,
                    "cannot serialize JSON output: " + e.getMessage(), e);
        }
    }

    static String validationJson(ValidationResult result, boolean raw) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("valid", result.valid());
        node.set("diagnostics", MAPPER.valueToTree(result.diagnostics()));
        return toJson(node, raw);
    }

    static void printValidation(ValidationResult result, boolean raw) {
        System.out.println(validationJson(result, raw));
    }

    static String logUrl(String region, String logGroupName) {
        if (logGroupName == null || logGroupName.isBlank()) {
            return null;
        }
        String effectiveRegion = region == null || region.isBlank() ? "us-east-1" : region;
        String encodedGroup = java.net.URLEncoder.encode(
                logGroupName, StandardCharsets.UTF_8).replace("+", "%20");
        return "https://console.aws.amazon.com/cloudwatch/home?region=" + effectiveRegion
                + "#logsV2:log-groups/log-group/" + encodedGroup;
    }

    private static ValidationDiagnostic contentDiagnostic(
            String code, String path, IOException exception) {
        Throwable cause = exception.getCause();
        if (cause instanceof JsonMappingException mapping) {
            String mappingPath = pathOf(mapping);
            String original = mapping.getOriginalMessage();
            String diagnosticCode = code;
            if (original != null && original.startsWith("Unrecognized field")) {
                diagnosticCode = code + "_UNKNOWN_FIELD";
            }
            return ValidationDiagnostic.error(
                    diagnosticCode,
                    mappingPath.isEmpty() ? path : mappingPath,
                    original == null ? mapping.getMessage() : original);
        }
        return ValidationDiagnostic.error(
                code, path, exception.getMessage() == null ? "invalid document" : exception.getMessage());
    }

    private static String pathOf(JsonMappingException exception) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference reference : exception.getPath()) {
            if (reference.getFieldName() != null) {
                if (path.length() > 0) {
                    path.append('.');
                }
                path.append(reference.getFieldName());
            } else if (reference.getIndex() >= 0) {
                path.append('[').append(reference.getIndex()).append(']');
            }
        }
        return path.toString();
    }
}