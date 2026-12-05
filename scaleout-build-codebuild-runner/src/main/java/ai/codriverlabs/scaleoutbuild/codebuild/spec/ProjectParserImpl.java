/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonMappingException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parser and validator for a CodeBuild project and the runner-owned configuration.
 *
 * <p>The project document is a real {@code batch-get-projects} object, so unrelated fields are
 * ignored by the model. Fields that would change execution semantics, however, are checked
 * explicitly and rejected rather than accepted as no-ops.
 */
public final class ProjectParserImpl implements ProjectParser {

    private static final Set<String> SUPPORTED_SOURCE_TYPES = Set.of(
            "CODECOMMIT", "GITHUB", "GITHUB_ENTERPRISE", "BITBUCKET", "S3", "NO_SOURCE");
    private static final Set<String> SUPPORTED_COMPUTE_TYPES = Set.of(
            "BUILD_GENERAL1_SMALL", "BUILD_GENERAL1_MEDIUM", "BUILD_GENERAL1_LARGE");
    private static final Set<String> SUPPORTED_ARTIFACT_TYPES = Set.of("S3", "NO_ARTIFACTS");
    private static final Set<String> SUPPORTED_ENV_VAR_TYPES = Set.of(
            "PLAINTEXT", "PARAMETER_STORE", "SECRETS_MANAGER");
    private static final Set<String> SUPPORTED_BACKENDS = Set.of("auto", "fargate", "microvm");

    private final ObjectMapper mapper;

    public ProjectParserImpl() {
        this.mapper = Json.strictJsonMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public CodeBuildProject parseProject(String json) throws IOException {
        if (json == null || json.isBlank()) {
            throw new IOException("project document is empty");
        }
        try {
            JsonNode root = mapper.readTree(json);
            if (root == null || !root.isObject()) {
                throw new IOException("project document must be a JSON object");
            }
            JsonNode projectNode = unwrapProject(root);
            return mapper.treeToValue(projectNode, CodeBuildProject.class);
        } catch (JsonProcessingException e) {
            throw new IOException("Invalid project JSON: " + originalMessage(e), e);
        }
    }

    @Override
    public RunnerConfig parseRunnerConfig(String json) throws IOException {
        if (json == null || json.isBlank()) {
            throw new IOException("runner configuration is empty");
        }
        try {
            JsonNode root = mapper.readTree(json);
            if (root == null || !root.isObject()) {
                throw new IOException("runner configuration must be a JSON object");
            }
            return mapper.treeToValue(root, RunnerConfig.class);
        } catch (JsonProcessingException e) {
            String path = pathOf(e);
            throw new IOException("Invalid runner configuration"
                    + (path.isEmpty() ? "" : " at " + path)
                    + ": " + originalMessage(e), e);
        }
    }

    @Override
    public ValidationResult validateProject(
            CodeBuildProject project, RunnerConfig runnerConfig) {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        validateProjectDocument(project, diagnostics);
        validateRunnerConfig(runnerConfig, project, diagnostics);
        return sorted(diagnostics);
    }

    /** Validates just the project portion, using default runner semantics. */
    public ValidationResult validateProject(CodeBuildProject project) {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        validateProjectDocument(project, diagnostics);
        return sorted(diagnostics);
    }

    /**
     * Validates a project JSON document, including unsupported fields that are intentionally not
     * part of the reduced {@link CodeBuildProject} model.
     */
    public ValidationResult validateProjectJson(
            String json, RunnerConfig runnerConfig) {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        final CodeBuildProject project;
        try {
            project = parseProject(json);
        } catch (IOException e) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_PROJECT", "", e.getMessage()));
            return sorted(diagnostics);
        }
        if (runnerConfig != null) {
            diagnostics.addAll(validateProject(project, runnerConfig).diagnostics());
        } else {
            diagnostics.addAll(validateProject(project).diagnostics());
        }
        return sorted(diagnostics);
    }

    private JsonNode unwrapProject(JsonNode root) throws IOException {
        if (!root.has("projects")) {
            return root;
        }
        JsonNode projects = root.get("projects");
        if (!projects.isArray() || projects.size() != 1 || !projects.get(0).isObject()) {
            throw new IOException(
                    "project document must contain exactly one project in the 'projects' array");
        }
        return projects.get(0);
    }

    // ── Project compatibility checks ─────────────────────────────────────────────────────────────

    private static void validateProjectDocument(
            CodeBuildProject project, List<ValidationDiagnostic> diagnostics) {
        if (project == null) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_PROJECT", "", "project is required"));
            return;
        }

        if (project.secondaryArtifacts() != null && !isEmptyValue(project.secondaryArtifacts())) {
            diagnostics.add(unsupported("secondaryArtifacts",
                    "secondary artifacts are not supported in phase 1"));
        }
        if (project.encryptionKey() != null && !isEmptyValue(project.encryptionKey())) {
            diagnostics.add(unsupported("encryptionKey",
                    "a customer-managed KMS key is not supported in phase 1"));
        }
        if (project.queuedTimeoutInMinutes() != null && project.queuedTimeoutInMinutes() > 0) {
            diagnostics.add(unsupported("queuedTimeoutInMinutes",
                    "queued-timeout semantics are not supported in phase 1"));
        }
        if (project.buildBatchConfig() != null && !isEmptyValue(project.buildBatchConfig())) {
            diagnostics.add(unsupported("buildBatchConfig",
                    "batch builds are not supported in phase 1"));
        }
        if (project.vpcConfig() != null && hasVpc(project.vpcConfig())) {
            diagnostics.add(unsupported("vpcConfig",
                    "VPC-only builds are not supported in phase 1"));
        }
        if (project.cache() != null && hasCache(project.cache())) {
            diagnostics.add(unsupported("cache",
                    "CodeBuild cache is not supported in phase 1"));
        }
        if (project.sourceVersion() != null && !project.sourceVersion().isBlank()) {
            diagnostics.add(unsupported("sourceVersion",
                    "source-version semantics are not supported; the caller provides the source tree"));
        }
        if (project.webhook() != null && !isEmptyValue(project.webhook())) {
            diagnostics.add(unsupported("webhook",
                    "webhook configuration is not used; trigger the CLI explicitly"));
        }
        if (project.secondarySourceVersions() != null
                && !isEmptyValue(project.secondarySourceVersions())) {
            diagnostics.add(unsupported("secondarySourceVersions",
                    "multiple source versions are not supported in phase 1"));
        }
        if (project.fileSystemLocations() != null
                && !isEmptyValue(project.fileSystemLocations())) {
            diagnostics.add(unsupported("fileSystemLocations",
                    "EFS file systems are not supported in phase 1"));
        }
        if (project.dockerServer() != null && !isEmptyValue(project.dockerServer())) {
            diagnostics.add(unsupported("dockerServer",
                    "a caller-supplied Docker server is not supported"));
        }

        if (project.source() != null) {
            String type = project.source().type();
            if (type != null && !type.isBlank()
                    && !SUPPORTED_SOURCE_TYPES.contains(type.toUpperCase(Locale.ROOT))) {
                diagnostics.add(unsupported("source.type",
                        "source type '" + type + "' is not supported; the caller must provide "
                                + "the source tree"));
            }
            if (fetchesSubmodules(project.source().gitSubmodulesConfig())) {
                diagnostics.add(unsupported("source.gitSubmodulesConfig",
                        "private Git submodules are not supported; vendor them into the source tree"));
            }
        }

        if (project.artifacts() != null) {
            String type = project.artifacts().type();
            if (type != null && !type.isBlank()
                    && !SUPPORTED_ARTIFACT_TYPES.contains(type.toUpperCase(Locale.ROOT))) {
                diagnostics.add(unsupported("artifacts.type",
                        "artifact type '" + type + "' is not supported; use S3 or NO_ARTIFACTS"));
            }
            String packaging = project.artifacts().packaging();
            if (packaging != null && !packaging.isBlank()
                    && !"NONE".equalsIgnoreCase(packaging)) {
                diagnostics.add(unsupported("artifacts.packaging",
                        "artifact packaging '" + packaging
                                + "' is not supported; the runner owns artifact layout"));
            }
            String namespaceType = project.artifacts().namespaceType();
            if (namespaceType != null && !namespaceType.isBlank()
                    && !"NONE".equalsIgnoreCase(namespaceType)) {
                diagnostics.add(unsupported("artifacts.namespaceType",
                        "artifact namespaceType '" + namespaceType
                                + "' is not supported; the runner owns artifact layout"));
            }
            if (project.artifacts().overrideArtifactName() != null
                    && !isEmptyValue(project.artifacts().overrideArtifactName())
                    && !Boolean.FALSE.equals(project.artifacts().overrideArtifactName())) {
                diagnostics.add(unsupported("artifacts.overrideArtifactName",
                        "overriding artifact names is not supported in phase 1"));
            }
        }

        CodeBuildProject.Environment environment = project.environment();
        if (environment != null) {
            String type = environment.type();
            if (type != null && !type.isBlank()
                    && !"LINUX_CONTAINER".equalsIgnoreCase(type)) {
                diagnostics.add(unsupported("environment.type",
                        "environment type '" + type
                                + "' is not supported; use LINUX_CONTAINER"));
            }
            String computeType = environment.computeType();
            if (computeType != null && !computeType.isBlank()
                    && !SUPPORTED_COMPUTE_TYPES.contains(computeType.toUpperCase(Locale.ROOT))) {
                diagnostics.add(unsupported("environment.computeType",
                        "compute type '" + computeType + "' is not supported"));
            }
            if (environment.registryCredential() != null
                    && !isEmptyValue(environment.registryCredential())) {
                diagnostics.add(unsupported("environment.registryCredential",
                        "private registry credentials are not supported in phase 1; use the "
                                + "runner image's own credentials"));
            }
            if (environment.imagePullCredentialsType() != null
                    && !environment.imagePullCredentialsType().isBlank()
                    && !"CODEBUILD".equalsIgnoreCase(environment.imagePullCredentialsType())) {
                diagnostics.add(unsupported("environment.imagePullCredentialsType",
                        "imagePullCredentialsType '" + environment.imagePullCredentialsType()
                                + "' is not supported; the runner uses its task role"));
            }
            if (environment.certificate() != null && !isEmptyValue(environment.certificate())) {
                diagnostics.add(unsupported("environment.certificate",
                        "a custom build certificate is not supported in phase 1"));
            }
            validateEnvironmentVariables(environment.environmentVariables(), diagnostics);
        }

        if (project.logsConfig() != null && hasS3Logs(project.logsConfig().s3Logs())) {
            diagnostics.add(unsupported("logsConfig.s3Logs",
                    "S3 log delivery is not supported in phase 1; use CloudWatch Logs"));
        }

        if (project.timeoutInMinutes() != null && project.timeoutInMinutes() < 1) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_PROJECT", "timeoutInMinutes",
                    "timeoutInMinutes must be at least 1"));
        }
    }

    private static void validateEnvironmentVariables(
            List<CodeBuildProject.EnvironmentVariable> variables,
            List<ValidationDiagnostic> diagnostics) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < variables.size(); i++) {
            CodeBuildProject.EnvironmentVariable variable = variables.get(i);
            String path = "environment.environmentVariables[" + i + "]";
            if (variable == null) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_PROJECT", path, "environment variable must not be null"));
                continue;
            }
            if (variable.name() == null || variable.name().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_PROJECT", path + ".name",
                        "environment variable name is required"));
            }
            String type = variable.type() == null || variable.type().isBlank()
                    ? "PLAINTEXT"
                    : variable.type().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_ENV_VAR_TYPES.contains(type)) {
                diagnostics.add(unsupported(path + ".type",
                        "environment variable type '" + variable.type()
                                + "' is not supported; use PLAINTEXT, PARAMETER_STORE, or "
                                + "SECRETS_MANAGER"));
            }
            if (variable.name() != null && !seen.add(variable.name())) {
                diagnostics.add(ValidationDiagnostic.error(
                        "DUPLICATE_ENVIRONMENT_VARIABLE", path + ".name",
                        "environment variable '" + variable.name() + "' is defined more than once"));
            }
        }
    }

    // ── Runner compatibility checks ──────────────────────────────────────────────────────────────

    private static void validateRunnerConfig(
            RunnerConfig runnerConfig,
            CodeBuildProject project,
            List<ValidationDiagnostic> diagnostics) {
        if (runnerConfig == null) {
            diagnostics.add(ValidationDiagnostic.warning(
                    "MISSING_RUNNER_CONFIG", "", "runner configuration is missing; using auto backend"));
            return;
        }

        String backend = runnerConfig.backend() == null
                ? "auto"
                : runnerConfig.backend().trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_BACKENDS.contains(backend)) {
            diagnostics.add(ValidationDiagnostic.error(
                    "UNSUPPORTED_RUNNER_BACKEND", "backend",
                    "backend '" + runnerConfig.backend()
                            + "' is not supported; use auto, fargate, or microvm"));
            return;
        }

        boolean privileged = project != null
                && project.environment() != null
                && Boolean.TRUE.equals(project.environment().privilegedMode());
        boolean microvmSelected = "microvm".equals(backend) || ("auto".equals(backend) && privileged);

        if ("fargate".equals(backend) && privileged) {
            diagnostics.add(ValidationDiagnostic.error(
                    "PRIVILEGED_MODE_REQUIRES_MICROVM", "environment.privilegedMode",
                    "privilegedMode=true requires the MicroVM backend; set runner backend to auto or microvm"));
        }

        if (microvmSelected && runnerConfig.microvm() == null) {
            diagnostics.add(ValidationDiagnostic.error(
                    "MISSING_RUNNER_BACKEND_CONFIG", "microvm",
                    "the MicroVM backend is selected but no microvm runner configuration is present"));
        }
        if (!microvmSelected && runnerConfig.fargate() == null) {
            diagnostics.add(ValidationDiagnostic.error(
                    "MISSING_RUNNER_BACKEND_CONFIG", "fargate",
                    "the Fargate backend is selected but no fargate runner configuration is present"));
        }

        RunnerConfig.Fargate fargate = runnerConfig.fargate();
        if (fargate != null) {
            if (fargate.clusterArn() == null || fargate.clusterArn().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "fargate.clusterArn",
                        "fargate.clusterArn is required when Fargate is selected"));
            }
            if (fargate.subnetIds().isEmpty()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "fargate.subnetIds",
                        "at least one Fargate subnet is required"));
            }
            if (fargate.taskExecutionRoleArn() == null || fargate.taskExecutionRoleArn().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "fargate.taskExecutionRoleArn",
                        "fargate.taskExecutionRoleArn is required when Fargate is selected"));
            }
            if (fargate.taskRoleArn() == null || fargate.taskRoleArn().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "fargate.taskRoleArn",
                        "fargate.taskRoleArn is required when Fargate is selected"));
            }
            if (fargate.cpu() != null && fargate.cpu() < 1) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "fargate.cpu", "fargate.cpu must be positive"));
            }
            if (fargate.memoryMiB() != null && fargate.memoryMiB() < 1) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "fargate.memoryMiB",
                        "fargate.memoryMiB must be positive"));
            }
        }

        if (fargate != null && project != null && project.environment() != null
                && project.environment().image() != null
                && !project.environment().image().isBlank()
                && !project.environment().image().equals(fargate.image())) {
            diagnostics.add(ValidationDiagnostic.warning(
                    "PROJECT_IMAGE_NOT_USED", "environment.image",
                    "the runner executes fargate.image ("
                            + (fargate.image() == null || fargate.image().isBlank()
                                    ? "the deployment default image" : fargate.image())
                            + "), not the CodeBuild project image; the runner image must contain "
                            + "the required toolchain"));
        }

        RunnerConfig.MicroVm microvm = runnerConfig.microvm();
        if (microvm != null) {
            if (microvm.imageArn() == null || microvm.imageArn().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "microvm.imageArn",
                        "microvm.imageArn is required when MicroVM is selected"));
            }
            if (microvm.imageVersion() == null || microvm.imageVersion().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "microvm.imageVersion",
                        "microvm.imageVersion is required when MicroVM is selected"));
            }
            if (microvm.executionRoleArn() == null || microvm.executionRoleArn().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "microvm.executionRoleArn",
                        "microvm.executionRoleArn is required when MicroVM is selected"));
            }
        }

        RunnerConfig.Docker docker = runnerConfig.docker();
        if (docker != null) {
            if (docker.repository() == null || docker.repository().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "docker.repository",
                        "docker.repository must be set when docker configuration is present"));
            }
            if (docker.imageTag() != null && docker.imageTag().isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "docker.imageTag",
                        "docker.imageTag must be non-blank when supplied"));
            }
        }

        RunnerConfig.Artifacts artifacts = runnerConfig.artifacts();
        if (artifacts != null && artifacts.prefix() != null) {
            String prefix = artifacts.prefix();
            if (prefix.startsWith("/") || hasParentSegment(prefix)) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "artifacts.prefix",
                        "artifacts.prefix must be a relative S3 key prefix without '..' segments"));
            }
        }

        for (String exclude : runnerConfig.sourceExcludes()) {
            if (exclude == null || exclude.isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_RUNNER_CONFIG", "sourceExcludes",
                        "sourceExcludes entries must be non-blank glob patterns"));
            }
        }
    }

    private static boolean fetchesSubmodules(Object gitSubmodulesConfig) {
        if (gitSubmodulesConfig instanceof Map<?, ?> map) {
            Object fetch = map.get("fetchSubmodules");
            return Boolean.TRUE.equals(fetch)
                    || (fetch != null && "true".equalsIgnoreCase(fetch.toString()));
        }
        return false;
    }

    private static boolean hasVpc(Object vpcConfig) {
        if (vpcConfig instanceof Map<?, ?> map) {
            Object vpcId = map.get("vpcId");
            return vpcId != null && !vpcId.toString().isBlank();
        }
        return !isEmptyValue(vpcConfig);
    }

    private static boolean hasS3Logs(Object value) {
        if (value instanceof Map<?, ?> map) {
            Object status = map.get("status");
            if (status != null && "DISABLED".equalsIgnoreCase(status.toString())) {
                return false;
            }
            return !map.isEmpty();
        }
        return !isEmptyValue(value);
    }

    private static boolean hasCache(Object cache) {
        if (cache instanceof Map<?, ?> map) {
            Object type = map.get("type");
            return type != null && !"NO_CACHE".equalsIgnoreCase(type.toString());
        }
        return !isEmptyValue(cache);
    }

    private static boolean isEmptyValue(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        if (value instanceof Iterable<?> iterable) {
            return !iterable.iterator().hasNext();
        }
        if (value instanceof String string) {
            return string.isBlank();
        }
        return false;
    }

    private static boolean hasParentSegment(String prefix) {
        for (String segment : prefix.split("/")) {
            if (segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static ValidationDiagnostic unsupported(String path, String message) {
        return ValidationDiagnostic.error("UNSUPPORTED_PROJECT_FIELD", path, message);
    }

    private static ValidationResult sorted(List<ValidationDiagnostic> diagnostics) {
        diagnostics.sort(Comparator
                .comparing(ValidationDiagnostic::path)
                .thenComparing(ValidationDiagnostic::code)
                .thenComparing(ValidationDiagnostic::message));
        return new ValidationResult(diagnostics);
    }

    private static String originalMessage(JsonProcessingException exception) {
        if (exception instanceof JsonMappingException mapping
                && mapping.getOriginalMessage() != null) {
            return mapping.getOriginalMessage();
        }
        String message = exception.getOriginalMessage();
        return message == null || message.isBlank() ? exception.getMessage() : message;
    }

    private static String pathOf(JsonProcessingException exception) {
        if (!(exception instanceof JsonMappingException mapping)) {
            return "";
        }
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference reference : mapping.getPath()) {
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