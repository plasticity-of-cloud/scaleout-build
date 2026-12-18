/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * One persistent, non-interactive Bash process for a job.
 *
 * <p>Commands are evaluated in the shell itself, so {@code cd}, exported variables, shell options
 * and functions survive across commands and phases exactly as they do for a buildspec 0.2 shell.
 * The exit status is captured through a random sentinel on a private file descriptor (fd 3) so a
 * command that redirects stdout cannot hide it. The command's stdin is {@code /dev/null} so it
 * cannot consume the control channel.
 *
 * <p>If the shell dies (for example because a command calls {@code exit}), the next command starts
 * a fresh shell in the last known working directory. Exported shell state is necessarily lost in
 * that case; this is the same practical limitation CodeBuild has when a command terminates its
 * shell.
 */
public final class PersistentBashSession implements AutoCloseable {

    private static final long POLL_MILLIS = 250;

    private final Path initialWorkingDirectory;
    private final Map<String, String> environment;
    private final PrintStream stdout;
    private final PrintStream stderr;
    private final String token = "SCALEOUT_" + UUID.randomUUID().toString().replace("-", "");

    private final Object lock = new Object();
    private Process process;
    private BufferedWriter stdin;
    private long generation;
    private boolean eof;
    private Completion completion;
    private Path currentWorkingDirectory;
    private boolean closed;
    private boolean hasStarted;

    public PersistentBashSession(Path workingDirectory, Map<String, String> environment,
            PrintStream stdout, PrintStream stderr) {
        this.initialWorkingDirectory = workingDirectory;
        this.environment = Map.copyOf(environment);
        this.stdout = stdout;
        this.stderr = stderr;
        this.currentWorkingDirectory = workingDirectory;
    }

    /** Result of one command. */
    public record CommandResult(int exitCode, boolean shellDied, boolean timedOut) {
    }

    private record Completion(int exitCode) {
    }

    /**
     * Runs one command in the persistent shell.
     *
     * @param buildSucceeding value exported as {@code CODEBUILD_BUILD_SUCCEEDING} for this command
     * @param timeoutMillis maximum wall-clock time; values &lt;= 0 fail immediately
     */
    public CommandResult execute(String command, boolean buildSucceeding, long timeoutMillis,
            JobControl control) {
        ensureStarted();
        if (timeoutMillis <= 0) {
            return new CommandResult(1, false, true);
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);

        synchronized (lock) {
            completion = null;
        }

        String script = "export CODEBUILD_BUILD_SUCCEEDING=" + (buildSucceeding ? "1" : "0") + "\n"
                + "eval " + shellQuote(command) + " </dev/null\n"
                + "__scaleout_ec=$?\n"
                + "printf '" + token + " %s\\n' \"$__scaleout_ec\" >&3\n";
        try {
            writeRaw(script);
        } catch (IOException e) {
            WorkerLog.warn("Failed to write to Bash: " + e.getMessage());
            killProcess();
            return new CommandResult(1, true, false);
        }

        boolean timedOut = false;
        while (true) {
            if (control != null) {
                try {
                    control.checkpoint();
                } catch (JobControl.CancelledException e) {
                    killProcess();
                    throw e;
                }
            }
            synchronized (lock) {
                if (completion != null) {
                    int exitCode = completion.exitCode();
                    completion = null;
                    refreshWorkingDirectory();
                    return new CommandResult(exitCode, false, false);
                }
                if (eof) {
                    completion = null;
                    int exitCode = shellExitAfterEof();
                    return new CommandResult(exitCode, true, false);
                }
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) {
                    timedOut = true;
                    break;
                }
                try {
                    long waitMillis = Math.min(POLL_MILLIS,
                            Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    lock.wait(waitMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    killProcess();
                    throw new JobControl.CancelledException();
                }
            }
        }
        if (timedOut) {
            WorkerLog.warn("Command exceeded its time budget; terminating the shell");
            killProcess();
            return new CommandResult(1, true, true);
        }
        throw new IllegalStateException("unreachable");
    }

    private void ensureStarted() {
        if (closed) {
            throw new WorkerException("Bash session is closed");
        }
        if (process != null && process.isAlive()) {
            return;
        }
        if (hasStarted) {
            WorkerLog.warn("Persistent shell exited; starting a new shell in "
                    + currentWorkingDirectory);
        }
        try {
            startProcess();
        } catch (IOException e) {
            throw new WorkerException("Failed to start Bash: " + e.getMessage(), e);
        }
    }

    private void startProcess() throws IOException {
        Path directory = currentWorkingDirectory;
        if (directory == null || !Files.isDirectory(directory)) {
            directory = initialWorkingDirectory;
        }
        Files.createDirectories(directory);

        ProcessBuilder builder = new ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-s");
        builder.directory(directory.toFile());
        Map<String, String> env = builder.environment();
        env.clear();
        env.putAll(environment);
        // A non-interactive shell can source BASH_ENV; the runner must not execute host files.
        env.remove("BASH_ENV");
        env.remove("ENV");
        env.put("CODEBUILD_BUILD_SUCCEEDING", "1");

        Process started = builder.start();
        long myGeneration;
        synchronized (lock) {
            process = started;
            stdin = new BufferedWriter(new OutputStreamWriter(started.getOutputStream(),
                    StandardCharsets.UTF_8));
            generation++;
            myGeneration = generation;
            eof = false;
            completion = null;
        }
        hasStarted = true;
        startStdoutReader(started, myGeneration);
        startStderrReader(started);
        writeRaw("exec 3>&1\n");
    }

    private void startStdoutReader(Process started, long myGeneration) {
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    started.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    int marker = line.indexOf(token);
                    if (marker >= 0) {
                        // The sentinel has no leading newline, so a command that did not
                        // terminate its own output leaves the cursor on the same line; print
                        // that prefix without adding a newline.
                        if (marker > 0) {
                            stdout.print(line.substring(0, marker));
                        }
                        int exitCode = parseExitCode(line.substring(marker + token.length()));
                        synchronized (lock) {
                            if (myGeneration == generation) {
                                completion = new Completion(exitCode);
                                lock.notifyAll();
                            }
                        }
                    } else {
                        stdout.println(line);
                    }
                }
            } catch (IOException ignored) {
                // Process teardown closes the stream.
            } finally {
                synchronized (lock) {
                    if (myGeneration == generation) {
                        eof = true;
                        lock.notifyAll();
                    }
                }
            }
        }, "scaleout-bash-stdout");
        reader.setDaemon(true);
        reader.start();
    }

    private void startStderrReader(Process started) {
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    started.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    stderr.println(line);
                }
            } catch (IOException ignored) {
                // Process teardown closes the stream.
            }
        }, "scaleout-bash-stderr");
        reader.setDaemon(true);
        reader.start();
    }

    private static int parseExitCode(String payload) {
        String value = payload.trim();
        int end = 0;
        if (end < value.length() && value.charAt(end) == '-') {
            end++;
        }
        while (end < value.length() && Character.isDigit(value.charAt(end))) {
            end++;
        }
        if (end == 0 || (end == 1 && value.charAt(0) == '-')) {
            return 1;
        }
        try {
            return Integer.parseInt(value.substring(0, end));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private int shellExitAfterEof() {
        Process current = process;
        if (current == null) {
            return 1;
        }
        if (current.isAlive()) {
            // stdout can close just before the process actually exits (e.g. `exit 7`), so give
            // the shell a brief chance to terminate and report its real exit code.
            try {
                if (!current.waitFor(750, TimeUnit.MILLISECONDS)) {
                    // The shell closed the protocol descriptor but did not exit (for example a
                    // command closed fd 3). It can no longer report status, so terminate it.
                    killProcess();
                    return 1;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                killProcess();
                return 1;
            }
        }
        try {
            return current.exitValue();
        } catch (IllegalThreadStateException e) {
            return 1;
        }
    }

    private void refreshWorkingDirectory() {
        Process current = process;
        if (current == null || !current.isAlive()) {
            return;
        }
        try {
            Path cwd = Path.of("/proc", Long.toString(current.pid()), "cwd");
            if (Files.exists(cwd)) {
                currentWorkingDirectory = cwd.toRealPath();
            }
        } catch (IOException | RuntimeException ignored) {
            // /proc is not available on every platform; keep the last known directory.
        }
    }

    private void writeRaw(String text) throws IOException {
        BufferedWriter writer = stdin;
        if (writer == null) {
            throw new IOException("Bash stdin is not available");
        }
        writer.write(text);
        writer.flush();
    }

    private void killProcess() {
        Process toKill;
        synchronized (lock) {
            toKill = process;
            generation++;
            eof = true;
            completion = null;
            lock.notifyAll();
        }
        if (toKill != null) {
            toKill.descendants().forEach(ProcessHandle::destroyForcibly);
            toKill.destroyForcibly();
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
        }
        killProcess();
        try {
            if (stdin != null) {
                stdin.close();
            }
        } catch (IOException ignored) {
            // Teardown.
        }
    }

    private static String shellQuote(String command) {
        return "'" + command.replace("'", "'\\''") + "'";
    }
}