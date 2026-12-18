/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.Buildspec;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.BuildspecParser;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.BuildspecParserImpl;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.CodeBuildProject;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ProjectParser;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ProjectParserImpl;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.RunnerConfig;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationDiagnostic;
import ai.codriverlabs.scaleoutbuild.codebuild.spec.ValidationResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compiles the supported buildspec/project subset into a deterministic, secret-free execution plan.
 *
 * <p>The compiler never resolves an SSM parameter or a Secrets Manager reference: it copies the
 * reference into the plan so the worker can resolve it inside the customer account. The only values
 * placed under {@code environment.variables} are values the caller explicitly declared as
 * plaintext.
 */
public final class PlanCompilerImpl implements PlanCompiler {

    /** Upper bound for a serialized plan. The plan lives in S3, not in the Step Functions input. */
    private static final int MAX_PLAN_BYTES = 4 * 1024 * 1024;

    private static final String DEFAULT_PREFIX = "runs";
    private static final String DEFAULT_LOG_GROUP = "/scaleout-codebuild/runner";

    private final BuildspecParser buildspecParser;
    private final ProjectParser projectParser;

    public PlanCompilerImpl() {
        this(new BuildspecParserImpl(), new ProjectParserImpl());
    }

    public PlanCompilerImpl(BuildspecParser buildspecParser, ProjectParser projectParser) {
        this.buildspecParser = buildspecParser == null ? new BuildspecParserImpl() : buildspecParser;
        this.projectParser = projectParser == null ? new ProjectParserImpl() : projectParser;
    }

    @Override
    public CompilationResult compile(
            CodeBuildProject project,
            Buildspec buildspec,
            RunnerConfig runnerConfig,
            CompileContext context) {
        if (context == null) {
            throw new IllegalArgumentException("context is required");
        }

        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        ValidationResult buildspecValidation = buildspecParser.validate(buildspec);
        ValidationResult projectValidation = projectParser.validateProject(project, runnerConfig);
        diagnostics.addAll(buildspecValidation.diagnostics());
        diagnostics.addAll(projectValidation.diagnostics());
        String logGroup = logGroupName(context, runnerConfig);
        String projectLogGroup = projectLogGroup(project);
        if (projectLogGroup != null && !projectLogGroup.equals(logGroup)) {
            diagnostics.add(ValidationDiagnostic.warning(
                    "PROJECT_LOG_GROUP_IGNORED", "logsConfig.cloudWatchLogs.groupName",
                    "the runner uses its deployment log group '" + logGroup
                            + "'; project log group '" + projectLogGroup + "' is not used"));
        }
        ValidationResult validation = new ValidationResult(diagnostics);
        if (!validation.valid()) {
            return new CompilationResult(null, validation);
        }

        Backend backend = selectBackend(project, runnerConfig);
        int timeoutMinutes = project != null && project.timeoutInMinutes() != null
                && project.timeoutInMinutes() > 0
                ? project.timeoutInMinutes()
                : 60;

        ExecutionPlan.Environment environment = environment(project, buildspec);
        List<ValidationDiagnostic> secretDiagnostics = secretAccessDiagnostics(
                environment, runnerConfig);
        if (!secretDiagnostics.isEmpty()) {
            List<ValidationDiagnostic> all = new ArrayList<>(diagnostics);
            all.addAll(secretDiagnostics);
            return new CompilationResult(null, new ValidationResult(all));
        }

        ExecutionPlan plan = new ExecutionPlan(
                1,
                context.runId(),
                "main",
                project == null ? null : project.name(),
                backend,
                timeoutMinutes,
                new ExecutionPlan.Source(
                        context.sourceBucket(), context.sourceKey(), context.sourceSha256()),
                new ExecutionPlan.Workspace(
                        workspaceBucket(context, runnerConfig),
                        workspacePrefix(context, runnerConfig)),
                environment,
                phases(buildspec),
                primaryArtifact(buildspec),
                secondaryArtifacts(buildspec),
                reports(buildspec),
                docker(runnerConfig, requiresDockerDaemon(project)),
                image(runnerConfig),
                cpu(project, runnerConfig),
                memoryMiB(project, runnerConfig),
                architecture(runnerConfig),
                logGroupName(context, runnerConfig),
                storagePrefix(context, runnerConfig));

        try {
            int size = Json.jsonMapper().writeValueAsBytes(plan).length;
            if (size > MAX_PLAN_BYTES) {
                List<ValidationDiagnostic> withSize = new ArrayList<>(diagnostics);
                withSize.add(ValidationDiagnostic.error(
                        "PLAN_TOO_LARGE", "plan",
                        "compiled plan is " + size + " bytes; the limit is " + MAX_PLAN_BYTES
                                + " bytes"));
                return new CompilationResult(null, new ValidationResult(withSize));
            }
        } catch (JsonProcessingException e) {
            List<ValidationDiagnostic> withSerialization = new ArrayList<>(diagnostics);
            withSerialization.add(ValidationDiagnostic.error(
                    "PLAN_SERIALIZATION_FAILED", "plan",
                    "the compiled plan could not be serialized: " + e.getMessage()));
            return new CompilationResult(null, new ValidationResult(withSerialization));
        }

        return new CompilationResult(plan, validation);
    }

    /**
     * Selects one backend for the whole job. A runner override is authoritative; {@code auto}
     * uses CodeBuild's {@code privilegedMode} as the explicit Docker-daemon signal.
     */
    public static Backend selectBackend(CodeBuildProject project, RunnerConfig runnerConfig) {
        String requested = runnerConfig == null || runnerConfig.backend() == null
                ? "auto"
                : runnerConfig.backend().trim().toLowerCase(Locale.ROOT);
        boolean privileged = project != null
                && project.environment() != null
                && Boolean.TRUE.equals(project.environment().privilegedMode());
        return switch (requested) {
            case "fargate" -> Backend.FARGATE;
            case "microvm" -> Backend.MICROVM;
            default -> privileged ? Backend.MICROVM : Backend.FARGATE;
        };
    }

    private static boolean requiresDockerDaemon(CodeBuildProject project) {
        return project != null
                && project.environment() != null
                && Boolean.TRUE.equals(project.environment().privilegedMode());
    }

    private static List<PhasePlan> phases(Buildspec buildspec) {
        List<PhasePlan> phases = new ArrayList<>();
        if (buildspec == null) {
            return phases;
        }
        for (String name : BuildspecParserImpl.PHASE_ORDER) {
            Buildspec.Phase phase = buildspec.phases().get(name);
            if (phase == null) {
                continue;
            }
            String onFailure = phase.onFailure();
            if (onFailure == null || onFailure.isBlank()) {
                // CodeBuild's implicit transition model: a failed build still allows post_build
                // and output collection to run, while install/pre_build failures stop the job.
                onFailure = "build".equals(name) ? "CONTINUE" : "ABORT";
            } else {
                onFailure = onFailure.trim().toUpperCase(Locale.ROOT);
            }
            phases.add(new PhasePlan(
                    name, phase.commands(), phase.finallyCommands(), onFailure));
        }
        return phases;
    }

    private static ExecutionPlan.Environment environment(
            CodeBuildProject project, Buildspec buildspec) {
        Map<String, String> variables = new TreeMap<>();
        Map<String, String> parameterStore = new TreeMap<>();
        Map<String, String> secretsManager = new TreeMap<>();

        if (project != null && project.environment() != null) {
            for (CodeBuildProject.EnvironmentVariable variable
                    : project.environment().environmentVariables()) {
                if (variable == null || variable.name() == null || variable.name().isBlank()) {
                    continue;
                }
                String type = variable.type() == null || variable.type().isBlank()
                        ? "PLAINTEXT"
                        : variable.type().toUpperCase(Locale.ROOT);
                String value = variable.value() == null ? "" : variable.value();
                switch (type) {
                    case "PARAMETER_STORE" -> parameterStore.put(variable.name(), value);
                    case "SECRETS_MANAGER" -> secretsManager.put(variable.name(), value);
                    default -> variables.put(variable.name(), value);
                }
            }
        }

        if (buildspec != null && buildspec.env() != null) {
            for (Map.Entry<String, String> entry : buildspec.env().variables().entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                variables.put(entry.getKey(), nullToEmpty(entry.getValue()));
                parameterStore.remove(entry.getKey());
                secretsManager.remove(entry.getKey());
            }
            for (Map.Entry<String, String> entry : buildspec.env().parameterStore().entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                parameterStore.put(entry.getKey(), nullToEmpty(entry.getValue()));
                variables.remove(entry.getKey());
                secretsManager.remove(entry.getKey());
            }
            for (Map.Entry<String, String> entry : buildspec.env().secretsManager().entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                secretsManager.put(entry.getKey(), nullToEmpty(entry.getValue()));
                variables.remove(entry.getKey());
                parameterStore.remove(entry.getKey());
            }
        }

        return new ExecutionPlan.Environment(variables, parameterStore, secretsManager);
    }

    private static ArtifactPlan primaryArtifact(Buildspec buildspec) {
        if (buildspec == null || buildspec.artifacts() == null) {
            return null;
        }
        Buildspec.Artifacts artifacts = buildspec.artifacts();
        return new ArtifactPlan(
                artifacts.name() == null || artifacts.name().isBlank()
                        ? "primary" : artifacts.name(),
                artifacts.files(),
                artifacts.baseDirectory(),
                Boolean.TRUE.equals(artifacts.discardPaths()),
                artifacts.excludePaths());
    }

    private static List<ArtifactPlan> secondaryArtifacts(Buildspec buildspec) {
        if (buildspec == null || buildspec.artifacts() == null) {
            return List.of();
        }
        Map<String, Buildspec.SecondaryArtifact> secondary =
                buildspec.artifacts().secondaryArtifacts();
        List<ArtifactPlan> plans = new ArrayList<>();
        for (String identifier : new TreeMap<>(secondary).keySet()) {
            Buildspec.SecondaryArtifact artifact = secondary.get(identifier);
            if (artifact == null) {
                continue;
            }
            plans.add(new ArtifactPlan(
                    identifier,
                    artifact.files(),
                    artifact.baseDirectory(),
                    Boolean.TRUE.equals(artifact.discardPaths()),
                    artifact.excludePaths()));
        }
        return plans;
    }

    private static List<ReportPlan> reports(Buildspec buildspec) {
        if (buildspec == null) {
            return List.of();
        }
        List<ReportPlan> plans = new ArrayList<>();
        Map<String, Buildspec.Report> reports = new TreeMap<>(buildspec.reports());
        for (Map.Entry<String, Buildspec.Report> entry : reports.entrySet()) {
            Buildspec.Report report = entry.getValue();
            if (report == null) {
                continue;
            }
            plans.add(new ReportPlan(
                    entry.getKey(),
                    report.files(),
                    report.baseDirectory(),
                    Boolean.TRUE.equals(report.discardPaths())));
        }
        return plans;
    }

    private static String workspaceBucket(
            CompileContext context, RunnerConfig runnerConfig) {
        String runnerBucket = runnerConfig == null || runnerConfig.artifacts() == null
                ? null
                : runnerConfig.artifacts().bucket();
        return firstNonBlank(context.artifactBucket(), runnerBucket, context.sourceBucket());
    }

    private static String image(RunnerConfig runnerConfig) {
        return runnerConfig == null || runnerConfig.fargate() == null
                ? null : runnerConfig.fargate().image();
    }

    private static int cpu(CodeBuildProject project, RunnerConfig runnerConfig) {
        if (runnerConfig != null && runnerConfig.fargate() != null
                && runnerConfig.fargate().cpu() != null) {
            return runnerConfig.fargate().cpu();
        }
        String compute = project == null || project.environment() == null
                ? null : project.environment().computeType();
        if (compute == null) {
            return 2048;
        }
        return switch (compute.toUpperCase(Locale.ROOT)) {
            case "BUILD_GENERAL1_SMALL" -> 2048;
            case "BUILD_GENERAL1_MEDIUM" -> 4096;
            case "BUILD_GENERAL1_LARGE" -> 8192;
            default -> 2048;
        };
    }

    private static int memoryMiB(CodeBuildProject project, RunnerConfig runnerConfig) {
        if (runnerConfig != null && runnerConfig.fargate() != null
                && runnerConfig.fargate().memoryMiB() != null) {
            return runnerConfig.fargate().memoryMiB();
        }
        String compute = project == null || project.environment() == null
                ? null : project.environment().computeType();
        if (compute == null) {
            return 4096;
        }
        return switch (compute.toUpperCase(Locale.ROOT)) {
            case "BUILD_GENERAL1_SMALL" -> 4096;
            case "BUILD_GENERAL1_MEDIUM" -> 8192;
            case "BUILD_GENERAL1_LARGE" -> 16384;
            default -> 4096;
        };
    }

    private static String architecture(RunnerConfig runnerConfig) {
        if (runnerConfig == null || runnerConfig.fargate() == null
                || runnerConfig.fargate().architecture() == null
                || runnerConfig.fargate().architecture().isBlank()) {
            return "x86_64";
        }
        return runnerConfig.fargate().architecture();
    }
    private static List<ValidationDiagnostic> secretAccessDiagnostics(
            ExecutionPlan.Environment environment, RunnerConfig runnerConfig) {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        List<String> allowedSecrets = runnerConfig == null || runnerConfig.security() == null
                ? List.of() : runnerConfig.security().allowedSecretArns();
        List<String> allowedParameters = runnerConfig == null || runnerConfig.security() == null
                ? List.of() : runnerConfig.security().allowedSsmParameterArns();
        for (String name : environment.secretsManager().keySet()) {
            String reference = environment.secretsManager().get(name);
            String secretId = secretId(reference);
            if (!allowed(secretId, allowedSecrets)) {
                diagnostics.add(ValidationDiagnostic.error(
                        "SECRET_NOT_ALLOWED", "environment.secretsManager." + name,
                        "secret reference is not in runner security.allowedSecretArns; "
                                + "the deployment must allow it before the buildspec can use it"));
            }
        }
        for (String name : environment.parameterStore().keySet()) {
            String reference = environment.parameterStore().get(name);
            if (!allowed(reference, allowedParameters)) {
                diagnostics.add(ValidationDiagnostic.error(
                        "PARAMETER_NOT_ALLOWED", "environment.parameterStore." + name,
                        "parameter reference is not in runner "
                                + "security.allowedSsmParameterArns; the deployment must allow it "
                                + "before the buildspec can use it"));
            }
        }
        return diagnostics;
    }

    private static String secretId(String reference) {
        if (reference == null) {
            return "";
        }
        if (!reference.startsWith("arn:")) {
            int colon = reference.indexOf(':');
            return colon >= 0 ? reference.substring(0, colon) : reference;
        }
        String[] parts = reference.split(":", -1);
        if (parts.length < 7) {
            return reference;
        }
        return String.join(":", java.util.Arrays.copyOfRange(parts, 0, 7));
    }

    private static boolean allowed(String reference, List<String> patterns) {
        if (reference == null || reference.isBlank()) {
            return false;
        }
        for (String pattern : patterns) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            if ("*".equals(pattern)) {
                return true;
            }
            String[] parts = pattern.split("\\*", -1);
            StringBuilder regex = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) {
                    regex.append(".*");
                }
                regex.append(java.util.regex.Pattern.quote(parts[i]));
            }
            if (reference.matches(regex.toString())) {
                return true;
            }
        }
        return false;
    }

    private static ExecutionPlan.Docker docker(
            RunnerConfig runnerConfig, boolean required) {
        if (runnerConfig == null || runnerConfig.docker() == null) {
            return new ExecutionPlan.Docker(required, null, null);
        }
        return new ExecutionPlan.Docker(
                required,
                runnerConfig.docker().repository(),
                runnerConfig.docker().imageTag());
    }

    private static String storagePrefix(
            CompileContext context, RunnerConfig runnerConfig) {
        String runnerPrefix = runnerConfig == null || runnerConfig.artifacts() == null
                ? null
                : runnerConfig.artifacts().prefix();
        String base = firstNonBlank(context.artifactPrefix(), runnerPrefix, DEFAULT_PREFIX);
        base = stripSlashes(base);
        return base.isEmpty() ? DEFAULT_PREFIX : base;
    }

    private static String workspacePrefix(
            CompileContext context, RunnerConfig runnerConfig) {
        return storagePrefix(context, runnerConfig) + "/" + context.runId()
                + "/workspace/main";
    }

    private static String projectLogGroup(CodeBuildProject project) {
        return project == null || project.logsConfig() == null
                || project.logsConfig().cloudWatchLogs() == null
                ? null : project.logsConfig().cloudWatchLogs().groupName();
    }

    private static String logGroupName(
            CompileContext context, RunnerConfig runnerConfig) {
        String runnerLog = runnerConfig == null || runnerConfig.logs() == null
                ? null
                : runnerConfig.logs().groupName();
        return firstNonBlank(context.logGroupName(), runnerLog, DEFAULT_LOG_GROUP);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String stripSlashes(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '/') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(start, end);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}