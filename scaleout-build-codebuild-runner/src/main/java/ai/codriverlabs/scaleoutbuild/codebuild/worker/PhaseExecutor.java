/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.PhaseResult;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.PhasePlan;
import java.util.concurrent.TimeUnit;

/** Executes one phase's command body and {@code finally} block. */
public final class PhaseExecutor {

    private final PersistentBashSession shell;

    public PhaseExecutor(PersistentBashSession shell) {
        this.shell = shell;
    }

    /** Outcome of one phase, including runner-side timeout/cancellation signals. */
    public record PhaseOutcome(
            String name,
            boolean success,
            int exitCode,
            long durationMillis,
            boolean timedOut,
            boolean cancelled) {

        public PhaseResult toPhaseResult() {
            return new PhaseResult(name, success ? RunState.SUCCEEDED.name() : RunState.FAILED.name(),
                    exitCode, durationMillis);
        }
    }

    public PhaseOutcome execute(PhasePlan phase, boolean jobSucceeding, long deadlineNanos,
            JobControl control) {
        long started = System.nanoTime();
        String name = phase.name();
        WorkerLog.phase(name, "starting");

        boolean failed = false;
        boolean timedOut = false;
        int lastFailureExit = 0;

        for (String command : phase.commands()) {
            control.checkpoint();
            long remaining = remainingMillis(deadlineNanos);
            if (remaining <= 0) {
                timedOut = true;
                failed = true;
                lastFailureExit = 1;
                WorkerLog.warn("Phase " + name + " exceeded the job time budget");
                break;
            }
            WorkerLog.command(name, command);
            PersistentBashSession.CommandResult result = shell.execute(command, jobSucceeding,
                    remaining, control);
            if (result.timedOut()) {
                timedOut = true;
                failed = true;
                lastFailureExit = 1;
                break;
            }
            if (result.exitCode() != 0) {
                failed = true;
                lastFailureExit = result.exitCode();
                WorkerLog.phase(name, "command failed with exit code " + result.exitCode());
                break;
            }
            if (result.shellDied()) {
                WorkerLog.warn("Shell exited while running a command in phase " + name);
            }
        }

        // finally runs after a failed body (but not after cancellation/timeout) and all of its
        // commands are attempted so diagnostics are preserved.
        if (!timedOut) {
            for (String command : phase.finallyCommands()) {
                control.checkpoint();
                long remaining = remainingMillis(deadlineNanos);
                if (remaining <= 0) {
                    timedOut = true;
                    failed = true;
                    lastFailureExit = 1;
                    WorkerLog.warn("Phase " + name + " exceeded the job time budget in finally");
                    break;
                }
                WorkerLog.command(name + ":finally", command);
                PersistentBashSession.CommandResult result = shell.execute(command, jobSucceeding && !failed,
                        remaining, control);
                if (result.timedOut()) {
                    timedOut = true;
                    failed = true;
                    lastFailureExit = 1;
                    break;
                }
                if (result.exitCode() != 0) {
                    failed = true;
                    lastFailureExit = result.exitCode();
                    WorkerLog.phase(name, "finally command failed with exit code "
                            + result.exitCode());
                }
            }
        }

        int exitCode = failed ? (lastFailureExit != 0 ? lastFailureExit : 1) : 0;
        long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        WorkerLog.phase(name, (failed ? "FAILED" : "SUCCEEDED") + " in " + durationMillis + " ms");
        return new PhaseOutcome(name, !failed, exitCode, durationMillis, timedOut, false);
    }

    private static long remainingMillis(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            return 0;
        }
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    /** Exposed for the job runner's failure message. */
    public static String failureReason(PhaseOutcome outcome) {
        if (outcome.success()) {
            return null;
        }
        if (outcome.timedOut()) {
            return "phase " + outcome.name() + " timed out";
        }
        return "phase " + outcome.name() + " failed with exit code " + outcome.exitCode();
    }
}