/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonMappingException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Strict YAML/JSON buildspec parser and compatibility validator.
 *
 * <p>Parsing is deliberately two-phase: the document is first read as a tree so every unknown field
 * can be reported with a stable path, then bound to the immutable buildspec model. This means a
 * caller receives all structural findings in one pass instead of only the first Jackson binding
 * failure, and an unknown CodeBuild feature can never be silently treated as a supported no-op.
 */
public final class BuildspecParserImpl implements BuildspecParser {

    /** Supported phase order, also used by the compiler. */
    public static final List<String> PHASE_ORDER =
            List.of("install", "pre_build", "build", "post_build");

    private static final Set<String> TOP_LEVEL_FIELDS = Set.of(
            "version", "run-as", "env", "phases", "reports", "artifacts", "cache", "batch", "proxy");
    private static final Set<String> ENV_FIELDS = Set.of(
            "shell", "variables", "parameter-store", "secrets-manager", "exported-variables",
            "git-credential-helper");
    private static final Set<String> PHASE_FIELDS = Set.of(
            "run-as", "on-failure", "runtime-versions", "commands", "finally");
    private static final Set<String> REPORT_FIELDS = Set.of(
            "files", "base-directory", "discard-paths", "file-format");
    private static final Set<String> ARTIFACT_FIELDS = Set.of(
            "files", "name", "discard-paths", "base-directory", "exclude-paths", "enable-symlinks",
            "s3-prefix", "secondary-artifacts");
    private static final Set<String> SECONDARY_ARTIFACT_FIELDS = Set.of(
            "files", "name", "discard-paths", "base-directory", "exclude-paths");
    private static final Set<String> CACHE_FIELDS = Set.of("type", "paths", "mode");
    private static final Set<String> BATCH_FIELDS = Set.of(
            "fast-fail", "build-list", "build-matrix", "build-graph", "build-fanout");
    private static final Set<String> PROXY_FIELDS = Set.of("upload-artifacts", "logs");

    private final ObjectMapper mapper;
    private final ObjectMapper lenientMapper;

    public BuildspecParserImpl() {
        this.mapper = Json.buildspecMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        ObjectMapper lenient = Json.buildspecMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        for (Class<?> modelType : List.of(
                Buildspec.class,
                Buildspec.Env.class,
                Buildspec.Phase.class,
                Buildspec.Artifacts.class,
                Buildspec.SecondaryArtifact.class,
                Buildspec.Report.class,
                Buildspec.Cache.class,
                Buildspec.Batch.class,
                Buildspec.Proxy.class)) {
            lenient.addMixIn(modelType, LenientUnknownFields.class);
        }
        this.lenientMapper = lenient;
    }

    /** Mix-in used only for validation, so unknown fields can coexist with semantic findings. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private abstract static class LenientUnknownFields {
    }

    @Override
    public Buildspec parse(String yaml) throws IOException {
        if (yaml == null || yaml.isBlank()) {
            throw new IOException("buildspec is empty");
        }
        JsonNode root = readTree(yaml);
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        checkDocument(root, diagnostics);
        if (ValidationDiagnostic.hasErrors(diagnostics)) {
            throw new IOException(summarize(diagnostics));
        }
        return bind(root);
    }

    @Override
    public ValidationResult validate(Buildspec buildspec) {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        if (buildspec == null) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", "", "buildspec is required"));
            return sorted(diagnostics);
        }
        validateVersion(buildspec, diagnostics);
        validateEnvironment(buildspec.env(), diagnostics);
        validatePhases(buildspec, diagnostics);
        validateReports(buildspec.reports(), diagnostics);
        validateArtifacts(buildspec.artifacts(), diagnostics);

        if (buildspec.runAs() != null && !buildspec.runAs().isBlank()) {
            diagnostics.add(unsupported("run-as",
                    "run-as is not supported; the runner uses the image's configured user"));
        }
        if (buildspec.proxy() != null) {
            diagnostics.add(unsupported("proxy",
                    "proxy is not supported by the runner"));
        }
        if (buildspec.batch() != null) {
            diagnostics.add(unsupported("batch",
                    "batch builds are not supported in phase 1"));
        }
        if (buildspec.cache() != null) {
            diagnostics.add(unsupported("cache",
                    "cache is not supported in phase 1; use a runner image with a warm toolchain"));
        }
        return sorted(diagnostics);
    }

    @Override
    public ValidationResult validate(String yaml) throws IOException {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        if (yaml == null || yaml.isBlank()) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", "", "buildspec is empty"));
            return new ValidationResult(diagnostics);
        }

        final JsonNode root;
        try {
            root = readTree(yaml);
        } catch (IOException e) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", "", e.getMessage()));
            return new ValidationResult(diagnostics);
        }

        checkDocument(root, diagnostics);
        try {
            Buildspec buildspec = bindLenient(root);
            diagnostics.addAll(validate(buildspec).diagnostics());
        } catch (IOException e) {
            if (!ValidationDiagnostic.hasErrors(diagnostics)) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_BUILDSPEC", "", e.getMessage()));
            }
        }
        return sorted(diagnostics);
    }

    /**
     * Binds with unknown fields ignored so semantic diagnostics can still be reported alongside
     * unknown-field findings. Structural/type errors were already reported by the tree pass.
     */
    private Buildspec bindLenient(JsonNode root) throws IOException {
        try {
            return lenientMapper.treeToValue(root, Buildspec.class);
        } catch (JsonProcessingException e) {
            String path = pathOf(e);
            String message = "Invalid buildspec"
                    + (path.isEmpty() ? "" : " at " + path)
                    + ": " + originalMessage(e);
            throw new IOException(message, e);
        }
    }

    private JsonNode readTree(String yaml) throws IOException {
        try {
            JsonNode root = mapper.readTree(yaml);
            if (root == null) {
                throw new IOException("buildspec is empty");
            }
            return root;
        } catch (JsonProcessingException e) {
            throw new IOException("Invalid buildspec YAML: " + originalMessage(e), e);
        }
    }

    private Buildspec bind(JsonNode root) throws IOException {
        try {
            return mapper.treeToValue(root, Buildspec.class);
        } catch (JsonProcessingException e) {
            String path = pathOf(e);
            String message = "Invalid buildspec"
                    + (path.isEmpty() ? "" : " at " + path)
                    + ": " + originalMessage(e);
            throw new IOException(message, e);
        }
    }

    // ── Structural/unknown-field checks ──────────────────────────────────────────────────────────

    private static void checkDocument(JsonNode root, List<ValidationDiagnostic> diagnostics) {
        if (!root.isObject()) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", "", "buildspec must be a YAML/JSON object"));
            return;
        }
        checkUnknownFields(root, "", TOP_LEVEL_FIELDS, diagnostics);

        JsonNode env = root.get("env");
        if (env != null && !env.isNull()) {
            if (requireObject(env, "env", diagnostics)) {
                checkUnknownFields(env, "env", ENV_FIELDS, diagnostics);
                requireStringMap(env.get("variables"), "env.variables", diagnostics);
                requireStringMap(env.get("parameter-store"), "env.parameter-store", diagnostics);
                requireStringMap(env.get("secrets-manager"), "env.secrets-manager", diagnostics);
                requireScalarArray(env.get("exported-variables"), "env.exported-variables",
                        diagnostics);
            }
        }

        JsonNode phases = root.get("phases");
        if (phases != null && !phases.isNull()) {
            if (requireObject(phases, "phases", diagnostics)) {
                Iterator<Map.Entry<String, JsonNode>> fields = phases.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    String phaseName = field.getKey();
                    String path = "phases." + phaseName;
                    if (!PHASE_ORDER.contains(phaseName)) {
                        diagnostics.add(unsupported(path,
                                "phase '" + phaseName + "' is not supported; supported phases are "
                                        + String.join(", ", PHASE_ORDER)));
                        continue;
                    }
                    JsonNode phase = field.getValue();
                    if (requireObject(phase, path, diagnostics)) {
                        checkUnknownFields(phase, path, PHASE_FIELDS, diagnostics);
                        requireScalarArray(phase.get("commands"), path + ".commands", diagnostics);
                        requireScalarArray(phase.get("finally"), path + ".finally", diagnostics);
                        requireStringMap(phase.get("runtime-versions"),
                                path + ".runtime-versions", diagnostics);
                    }
                }
            }
        }

        JsonNode reports = root.get("reports");
        if (reports != null && !reports.isNull()) {
            if (requireObject(reports, "reports", diagnostics)) {
                Iterator<Map.Entry<String, JsonNode>> fields = reports.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    String path = "reports." + field.getKey();
                    if (requireObject(field.getValue(), path, diagnostics)) {
                        checkUnknownFields(field.getValue(), path, REPORT_FIELDS, diagnostics);
                        requireScalarArray(field.getValue().get("files"), path + ".files",
                                diagnostics);
                    }
                }
            }
        }

        JsonNode artifacts = root.get("artifacts");
        if (artifacts != null && !artifacts.isNull()) {
            checkArtifact(artifacts, "artifacts", diagnostics);
        }

        JsonNode cache = root.get("cache");
        if (cache != null && !cache.isNull() && requireObject(cache, "cache", diagnostics)) {
            checkUnknownFields(cache, "cache", CACHE_FIELDS, diagnostics);
        }

        JsonNode batch = root.get("batch");
        if (batch != null && !batch.isNull() && requireObject(batch, "batch", diagnostics)) {
            checkUnknownFields(batch, "batch", BATCH_FIELDS, diagnostics);
        }

        JsonNode proxy = root.get("proxy");
        if (proxy != null && !proxy.isNull() && requireObject(proxy, "proxy", diagnostics)) {
            checkUnknownFields(proxy, "proxy", PROXY_FIELDS, diagnostics);
        }
    }

    private static void checkArtifact(
            JsonNode artifacts, String path, List<ValidationDiagnostic> diagnostics) {
        if (!requireObject(artifacts, path, diagnostics)) {
            return;
        }
        checkUnknownFields(artifacts, path, ARTIFACT_FIELDS, diagnostics);
        requireScalarArray(artifacts.get("files"), path + ".files", diagnostics);
        requireScalarArray(artifacts.get("exclude-paths"), path + ".exclude-paths", diagnostics);

        JsonNode secondary = artifacts.get("secondary-artifacts");
        if (secondary != null && !secondary.isNull() && requireObject(
                secondary, path + ".secondary-artifacts", diagnostics)) {
            Iterator<Map.Entry<String, JsonNode>> fields = secondary.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String secondaryPath = path + ".secondary-artifacts." + field.getKey();
                if (requireObject(field.getValue(), secondaryPath, diagnostics)) {
                    checkUnknownFields(field.getValue(), secondaryPath, SECONDARY_ARTIFACT_FIELDS,
                            diagnostics);
                    requireScalarArray(field.getValue().get("files"), secondaryPath + ".files",
                            diagnostics);
                    requireScalarArray(field.getValue().get("exclude-paths"),
                            secondaryPath + ".exclude-paths", diagnostics);
                }
            }
        }
    }

    private static void checkUnknownFields(
            JsonNode node,
            String path,
            Set<String> allowed,
            List<ValidationDiagnostic> diagnostics) {
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!allowed.contains(field.getKey())) {
                String fieldPath = path.isEmpty() ? field.getKey() : path + "." + field.getKey();
                diagnostics.add(ValidationDiagnostic.error(
                        "UNKNOWN_BUILDSPEC_FIELD",
                        fieldPath,
                        "unknown buildspec field '" + field.getKey()
                                + "'; it would otherwise be silently ignored"));
            }
        }
    }

    private static boolean requireObject(
            JsonNode node, String path, List<ValidationDiagnostic> diagnostics) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (!node.isObject()) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", path, "expected an object"));
            return false;
        }
        return true;
    }

    private static void requireStringMap(
            JsonNode node, String path, List<ValidationDiagnostic> diagnostics) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", path, "expected a map of names to scalar values"));
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!field.getValue().isValueNode() || field.getValue().isNull()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_BUILDSPEC", path + "." + field.getKey(),
                        "environment values must be scalars"));
            }
        }
    }

    private static void requireScalarArray(
            JsonNode node, String path, List<ValidationDiagnostic> diagnostics) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isArray()) {
            diagnostics.add(ValidationDiagnostic.error(
                    "INVALID_BUILDSPEC", path, "expected an array of scalar values"));
            return;
        }
        for (int i = 0; i < node.size(); i++) {
            JsonNode element = node.get(i);
            if (!element.isValueNode()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_BUILDSPEC", path + "[" + i + "]",
                        "expected a scalar value"));
            }
        }
    }

    // ── Semantic compatibility checks ────────────────────────────────────────────────────────────

    private static void validateVersion(
            Buildspec buildspec, List<ValidationDiagnostic> diagnostics) {
        String version = buildspec.version();
        if (version == null || version.isBlank()) {
            diagnostics.add(ValidationDiagnostic.error(
                    "MISSING_BUILDSPEC_FIELD", "version",
                    "version is required; only buildspec 0.2 is supported"));
        } else if (!"0.2".equals(version.trim())) {
            diagnostics.add(ValidationDiagnostic.error(
                    "UNSUPPORTED_BUILDSPEC_VERSION", "version",
                    "buildspec version '" + version + "' is not supported; use 0.2"));
        }
    }

    private static void validateEnvironment(
            Buildspec.Env env, List<ValidationDiagnostic> diagnostics) {
        if (env == null) {
            return;
        }
        if (env.shell() != null && !env.shell().isBlank()) {
            diagnostics.add(unsupported("env.shell",
                    "env.shell is not supported; the runner uses /bin/bash"));
        }
        if (!env.exportedVariables().isEmpty()) {
            diagnostics.add(unsupported("env.exported-variables",
                    "env.exported-variables is not supported; there is no CodePipeline integration"));
        }
        if (env.gitCredentialHelper() != null && !env.gitCredentialHelper().isBlank()) {
            diagnostics.add(unsupported("env.git-credential-helper",
                    "env.git-credential-helper is not supported; provide the source tree instead"));
        }

        Set<String> allNames = new TreeSet<>();
        allNames.addAll(env.variables().keySet());
        allNames.addAll(env.parameterStore().keySet());
        allNames.addAll(env.secretsManager().keySet());
        for (String name : allNames) {
            if (name == null || name.isBlank()) {
                diagnostics.add(ValidationDiagnostic.error(
                        "INVALID_ENVIRONMENT_VARIABLE", "env",
                        "environment variable names must not be blank"));
                continue;
            }
            int definitions = (env.variables().containsKey(name) ? 1 : 0)
                    + (env.parameterStore().containsKey(name) ? 1 : 0)
                    + (env.secretsManager().containsKey(name) ? 1 : 0);
            if (definitions > 1) {
                diagnostics.add(ValidationDiagnostic.error(
                        "DUPLICATE_ENVIRONMENT_VARIABLE", "env",
                        "environment variable '" + name
                                + "' is defined in more than one env section"));
            }
        }
    }

    private static void validatePhases(
            Buildspec buildspec, List<ValidationDiagnostic> diagnostics) {
        for (String phaseName : buildspec.phases().keySet()) {
            if (!PHASE_ORDER.contains(phaseName)) {
                diagnostics.add(unsupported("phases." + phaseName,
                        "phase '" + phaseName + "' is not supported; supported phases are "
                                + String.join(", ", PHASE_ORDER)));
            }
        }

        for (String phaseName : PHASE_ORDER) {
            Buildspec.Phase phase = buildspec.phases().get(phaseName);
            if (phase == null) {
                continue;
            }
            String path = "phases." + phaseName;
            if (phase.runAs() != null && !phase.runAs().isBlank()) {
                diagnostics.add(unsupported(path + ".run-as",
                        "run-as is not supported; the runner uses the image's configured user"));
            }
            if (!phase.runtimeVersions().isEmpty()) {
                diagnostics.add(unsupported(path + ".runtime-versions",
                        "runtime-versions is not supported; use a runner image containing the toolchain"));
            }
            String onFailure = phase.onFailure();
            if (onFailure != null && !onFailure.isBlank()) {
                String normalized = onFailure.trim().toUpperCase();
                if (normalized.startsWith("RETRY")) {
                    diagnostics.add(unsupported(path + ".on-failure",
                            "on-failure " + onFailure + " is not supported in phase 1; use ABORT or CONTINUE"));
                } else if (!normalized.equals("ABORT") && !normalized.equals("CONTINUE")) {
                    diagnostics.add(ValidationDiagnostic.error(
                            "INVALID_ON_FAILURE", path + ".on-failure",
                            "on-failure must be ABORT or CONTINUE"));
                }
            }
        }
    }

    private static void validateReports(
            Map<String, Buildspec.Report> reports, List<ValidationDiagnostic> diagnostics) {
        for (String group : new TreeSet<>(reports.keySet())) {
            Buildspec.Report report = reports.get(group);
            if (report == null) {
                continue;
            }
            String format = report.fileFormat();
            if (format != null && !format.isBlank()
                    && !"JUNITXML".equalsIgnoreCase(format.trim())) {
                diagnostics.add(unsupported("reports." + group + ".file-format",
                        "report format '" + format + "' is not supported; only JUNITXML is supported"));
            }
        }
    }

    private static void validateArtifacts(
            Buildspec.Artifacts artifacts, List<ValidationDiagnostic> diagnostics) {
        if (artifacts == null) {
            return;
        }
        if (Boolean.TRUE.equals(artifacts.enableSymlinks())) {
            diagnostics.add(unsupported("artifacts.enable-symlinks",
                    "artifacts.enable-symlinks is not supported; symlinks leaving the workspace are rejected"));
        }
        if (artifacts.s3Prefix() != null && !artifacts.s3Prefix().isBlank()) {
            diagnostics.add(unsupported("artifacts.s3-prefix",
                    "artifacts.s3-prefix is not supported; the runner owns the artifact layout"));
        }
        if (artifacts.secondaryArtifacts().containsKey("primary")) {
            diagnostics.add(ValidationDiagnostic.error(
                    "DUPLICATE_ARTIFACT_IDENTIFIER", "artifacts.secondary-artifacts.primary",
                    "the secondary artifact identifier 'primary' is reserved for the primary artifact"));
        }
    }

    private static ValidationDiagnostic unsupported(String path, String message) {
        return ValidationDiagnostic.error("UNSUPPORTED_BUILDSPEC_FIELD", path, message);
    }

    private static ValidationResult sorted(List<ValidationDiagnostic> diagnostics) {
        diagnostics.sort(Comparator
                .comparing(ValidationDiagnostic::path)
                .thenComparing(ValidationDiagnostic::code)
                .thenComparing(ValidationDiagnostic::message));
        return new ValidationResult(diagnostics);
    }

    private static String summarize(List<ValidationDiagnostic> diagnostics) {
        return diagnostics.stream()
                .filter(d -> d.severity() == ValidationDiagnostic.Severity.ERROR)
                .map(d -> d.path() + ": " + d.message())
                .reduce((a, b) -> a + "; " + b)
                .orElse("invalid buildspec");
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