/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Extracts a source bundle without allowing entries to escape the target directory.
 *
 * <p>Entries are always written as regular files. In particular a zip entry carrying Unix
 * symlink metadata is materialised as an ordinary file containing the link text, so a malicious
 * archive cannot make the worker follow a link outside the workspace. Absolute paths, drive-letter
 * paths and any normalised path outside the target are rejected.
 */
public final class ZipExtractor {

    private static final int BUFFER_SIZE = 64 * 1024;

    private ZipExtractor() {
    }

    public static void extract(Path zipFile, Path targetDirectory) throws IOException {
        Path root = targetDirectory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path realRoot = root.toRealPath();

        try (InputStream fileIn = Files.newInputStream(zipFile);
                ZipInputStream zip = new ZipInputStream(fileIn)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                validateEntryName(name);

                Path destination = root.resolve(name).normalize();
                if (!destination.startsWith(root)) {
                    throw new WorkerException("Zip entry escapes the workspace: " + name);
                }
                // The target directory is freshly created and never contains symlinks, but verify
                // the parent after resolution as well so future changes keep the invariant.
                Path parent = destination.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                    if (!parent.toRealPath().startsWith(realRoot)) {
                        throw new WorkerException("Zip entry escapes the workspace: " + name);
                    }
                }

                if (entry.isDirectory() || name.endsWith("/")) {
                    Files.createDirectories(destination);
                    continue;
                }

                boolean executable = isExecutableName(name);
                try (OutputStream out = Files.newOutputStream(destination,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[BUFFER_SIZE];
                    int read;
                    boolean firstChunk = true;
                    while ((read = zip.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        if (firstChunk && !executable) {
                            executable = hasShebang(buffer, read);
                        }
                        firstChunk = false;
                    }
                }
                setPermissions(destination, executable);
                zip.closeEntry();
            }
        }
    }

    private static boolean hasShebang(byte[] buffer, int length) {
        return length >= 2 && buffer[0] == '#' && buffer[1] == '!';
    }

    private static boolean isExecutableName(String name) {
        String file = name;
        int slash = file.lastIndexOf('/');
        if (slash >= 0) {
            file = file.substring(slash + 1);
        }
        return file.endsWith(".sh") || file.equals("gradlew") || file.equals("mvnw")
                || file.equals("gradlew.bat") || file.equals("mvnw.cmd") || file.equals("mvnw.bat");
    }

    private static void setPermissions(Path file, boolean executable) {
        try {
            Set<PosixFilePermission> permissions = executable
                    ? Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ,
                            PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
                            PosixFilePermission.OTHERS_EXECUTE)
                    : Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ);
            Files.setPosixFilePermissions(file, permissions);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX file systems (or a restricted sandbox) keep their default permissions.
        }
    }

    private static void validateEntryName(String name) {
        if (name == null || name.isEmpty()) {
            throw new WorkerException("Zip entry has an empty name");
        }
        if (name.indexOf('\0') >= 0) {
            throw new WorkerException("Zip entry name contains a NUL byte");
        }
        String normalized = name.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:/.*")) {
            throw new WorkerException("Zip entry uses an absolute path: " + name);
        }
        Path entryPath = Path.of(normalized);
        if (entryPath.isAbsolute()) {
            throw new WorkerException("Zip entry uses an absolute path: " + name);
        }
        for (Path segment : entryPath) {
            if (segment.toString().equals("..")) {
                throw new WorkerException("Zip entry escapes the workspace: " + name);
            }
        }
    }
}