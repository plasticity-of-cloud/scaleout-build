/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

/**
 * Small stdout/stderr logger used by the worker.
 *
 * <p>The worker deliberately avoids SLF4J for its own messages: the process-wide masking stream is
 * installed before any third-party logging backend can capture the original {@code System.out} or
 * {@code System.err}, so every line the worker writes passes through the masker.
 */
public final class WorkerLog {

    private WorkerLog() {
    }

    public static void info(String message) {
        System.out.println("[scaleout-runner] " + message);
    }

    public static void warn(String message) {
        System.err.println("[scaleout-runner] WARN " + message);
    }

    public static void error(String message) {
        System.err.println("[scaleout-runner] ERROR " + message);
    }

    public static void error(String message, Throwable failure) {
        error(message + ": " + failure);
        if (failure != null) {
            failure.printStackTrace(System.err);
        }
    }

    public static void phase(String phase, String message) {
        System.out.println("[scaleout-runner][" + phase + "] " + message);
    }

    public static void command(String phase, String command) {
        String prefix = "[scaleout-runner][" + phase + "] > ";
        String[] lines = command.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            System.out.println(i == 0 ? prefix + lines[i] : "  " + lines[i]);
        }
    }
}