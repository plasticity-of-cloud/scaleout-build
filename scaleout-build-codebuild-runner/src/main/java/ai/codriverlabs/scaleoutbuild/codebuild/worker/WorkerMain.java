/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.nio.file.Path;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Worker entry point.
 *
 * <p>Two modes are supported:
 * <ul>
 *   <li>Fargate: {@code worker --plan-uri s3://bucket/runs/.../plan.json}. The job runs to
 *       completion and the JVM exits 0 only for a SUCCEEDED status.</li>
 *   <li>MicroVM: {@code worker --hook-server [--port 9000]} (also the default when no arguments
 *       are supplied). Lifecycle hooks are served under
 *       {@code /aws/lambda-microvms/runtime/v1}.</li>
 * </ul>
 */
public final class WorkerMain {

    private static final int DEFAULT_HOOK_PORT = 9000;

    private final SecretMasker masker;

    private WorkerMain(SecretMasker masker) {
        this.masker = masker;
    }

    public static void main(String[] args) {
        // Install masking before any AWS/SLF4J class can capture the original streams.
        SecretMasker masker = new SecretMasker();
        System.setOut(SecretMasker.maskingPrintStream(
                new FileOutputStream(FileDescriptor.out), masker));
        System.setErr(SecretMasker.maskingPrintStream(
                new FileOutputStream(FileDescriptor.err), masker));
        System.setProperty("org.slf4j.simpleLogger.logFile", "System.out");

        int exitCode = new WorkerMain(masker).run(args);
        System.out.flush();
        System.err.flush();
        if (exitCode >= 0) {
            System.exit(exitCode);
        }
    }

    private int run(String[] args) {
        Arguments parsed;
        try {
            parsed = Arguments.parse(args);
        } catch (IllegalArgumentException e) {
            WorkerLog.error(e.getMessage());
            printUsage();
            return 2;
        }
        if (parsed.help) {
            printUsage();
            return 0;
        }

        Path workRoot = parsed.workDirectory != null ? parsed.workDirectory
                : Path.of(System.getenv().getOrDefault("SCALEOUT_RUNNER_WORK_DIR",
                        System.getenv().getOrDefault("SCALEOUT_RUNNER_WORKSPACE",
                                "/tmp/scaleout-runner")));
        int port = parsed.port != null ? parsed.port : hookPort();

        String planUri = parsed.planUri;
        if (planUri == null && !parsed.hookServer && args.length == 0) {
            String envPlan = environmentPlanUri();
            if (envPlan != null) {
                planUri = envPlan;
            } else {
                parsed.hookServer = true;
            }
        }

        S3Client s3;
        try {
            s3 = S3Client.builder()
                    .httpClientBuilder(UrlConnectionHttpClient.builder())
                    .build();
        } catch (RuntimeException e) {
            WorkerLog.error("Failed to create S3 client: " + e.getMessage());
            return 1;
        }

        JobControl control = new JobControl();
        WorkerJob job = new WorkerJob(s3, masker, control, workRoot);

        if (parsed.hookServer && planUri == null) {
            MicroVmHookServer server = new MicroVmHookServer(job, control);
            try {
                server.start(port);
            } catch (RuntimeException | java.io.IOException e) {
                WorkerLog.error("Failed to start MicroVM hook server: " + e.getMessage());
                closeQuietly(s3);
                return 1;
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                closeQuietly(s3);
            }, "scaleout-runner-shutdown"));
            return -1; // main returns; the HTTP server keeps the JVM alive.
        }

        try {
            JobStatus status = job.run(planUri);
            boolean succeeded = status != null
                    && RunState.SUCCEEDED.name().equals(status.status());
            return succeeded ? 0 : 1;
        } catch (Throwable t) {
            WorkerLog.error("Worker failed", t);
            return 1;
        } finally {
            closeQuietly(s3);
        }
    }

    private static String environmentPlanUri() {
        for (String name : new String[] {"SCALEOUT_RUNNER_PLAN_URI",
            "SCALEOUT_RUNNER_PLAN_S3_URI", "SCALEOUT_RUNNER_PLAN"}) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static int hookPort() {
        String value = System.getenv("SCALEOUT_RUNNER_PORT");
        if (value == null || value.isBlank()) {
            value = System.getenv("SCALEOUT_RUNNER_HOOK_PORT");
        }
        if (value == null || value.isBlank()) {
            value = System.getenv("PORT");
        }
        if (value == null || value.isBlank()) {
            return DEFAULT_HOOK_PORT;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_HOOK_PORT;
        }
    }

    private static void closeQuietly(S3Client s3) {
        try {
            s3.close();
        } catch (RuntimeException ignored) {
            // Teardown.
        }
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  worker --plan-uri s3://bucket/runs/<runId>/plan.json");
        System.out.println("  worker --hook-server [--port 9000] [--workspace-dir /tmp/...]");
        System.out.println("Environment:");
        System.out.println("  SCALEOUT_RUNNER_TABLE       DynamoDB run/job table for heartbeats");
        System.out.println("  SCALEOUT_RUNNER_WORK_DIR    local workspace root");
        System.out.println("  SCALEOUT_RUNNER_PLAN_URI    fallback plan for --hook-server/Fargate");
        System.out.println("  SCALEOUT_RUNNER_PORT        hook server port (default 9000)");
    }

    private static final class Arguments {
        private boolean help;
        private boolean hookServer;
        private String planUri;
        private Integer port;
        private Path workDirectory;

        static Arguments parse(String[] args) {
            Arguments parsed = new Arguments();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--help", "-h" -> parsed.help = true;
                    case "--hook-server" -> parsed.hookServer = true;
                    case "--plan-uri", "--plan" -> {
                        parsed.planUri = requireValue(args, ++i, arg);
                        parsed.hookServer = false;
                    }
                    case "--port" -> parsed.port = parsePort(requireValue(args, ++i, arg));
                    case "--workspace-dir" -> parsed.workDirectory
                            = Path.of(requireValue(args, ++i, arg));
                    default -> {
                        if (arg.startsWith("--plan-uri=")) {
                            parsed.planUri = arg.substring("--plan-uri=".length());
                            parsed.hookServer = false;
                        } else if (arg.startsWith("--plan=")) {
                            parsed.planUri = arg.substring("--plan=".length());
                            parsed.hookServer = false;
                        } else if (arg.startsWith("--port=")) {
                            parsed.port = parsePort(arg.substring("--port=".length()));
                        } else if (arg.startsWith("--workspace-dir=")) {
                            parsed.workDirectory = Path.of(
                                    arg.substring("--workspace-dir=".length()));
                        } else {
                            throw new IllegalArgumentException("Unknown argument: " + arg);
                        }
                    }
                }
            }
            return parsed;
        }

        private static String requireValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " requires a value");
            }
            return args[index];
        }

        private static int parsePort(String value) {
            try {
                int port = Integer.parseInt(value);
                if (port < 1 || port > 65535) {
                    throw new NumberFormatException("out of range");
                }
                return port;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid port: " + value);
            }
        }
    }
}