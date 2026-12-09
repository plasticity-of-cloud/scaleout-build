/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds the source bundle uploaded by {@code run}.
 *
 * <p>The archive is deterministic for a given tree: entries are sorted, timestamps are fixed, and
 * the digest covers the resulting zip bytes. That digest is stored in the plan and verified by the
 * worker before extraction.
 */
final class SourcePackager {

    private static final Set<String> DEFAULT_EXCLUDED_SEGMENTS =
            Set.of(".git", "target", "node_modules");

    private SourcePackager() {
    }

    /** A temporary zip plus its SHA-256 digest; closing deletes the temporary file. */
    static final class SourcePackage implements AutoCloseable {
        private final Path archive;
        private final String sha256;
        private final long size;

        SourcePackage(Path archive, String sha256, long size) {
            this.archive = archive;
            this.sha256 = sha256;
            this.size = size;
        }

        Path archive() {
            return archive;
        }

        String sha256() {
            return sha256;
        }

        long size() {
            return size;
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException ignored) {
                // Temporary file cleanup is best-effort.
            }
        }
    }

    private record Entry(String relative, Path path, boolean directory) {
    }

    static SourcePackage pack(Path sourceDirectory, List<String> customExcludes) throws IOException {
        if (sourceDirectory == null || !Files.isDirectory(sourceDirectory)) {
            throw new IOException("source is not a directory: " + sourceDirectory);
        }
        Path root = sourceDirectory.toAbsolutePath().normalize();
        List<String> patterns = customExcludes == null ? List.of() : customExcludes;
        List<Entry> entries = new ArrayList<>();

        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(
                    Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                String relative = relative(root, dir);
                if (isExcluded(relative, patterns)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                entries.add(new Entry(relative, dir, true));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    return FileVisitResult.CONTINUE;
                }
                String relative = relative(root, file);
                if (!isExcluded(relative, patterns)) {
                    entries.add(new Entry(relative, file, false));
                }
                return FileVisitResult.CONTINUE;
            }
        });

        entries.sort(Comparator.comparing(Entry::relative));

        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is not available", e);
        }

        Path archive = Files.createTempFile("scaleout-codebuild-source-", ".zip");
        try {
            try (OutputStream fileOut = Files.newOutputStream(archive);
                    java.security.DigestOutputStream digestOut =
                            new java.security.DigestOutputStream(fileOut, digest);
                    ZipOutputStream zip = new ZipOutputStream(digestOut)) {
                for (Entry entry : entries) {
                    String name = entry.directory()
                            ? entry.relative() + "/"
                            : entry.relative();
                    ZipEntry zipEntry = new ZipEntry(name);
                    zipEntry.setTime(0L);
                    zip.putNextEntry(zipEntry);
                    if (!entry.directory()) {
                        Files.copy(entry.path(), zip);
                    }
                    zip.closeEntry();
                }
            }
            String sha256 = HexFormat.of().formatHex(digest.digest());
            return new SourcePackage(archive, sha256, Files.size(archive));
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException ignored) {
                // Preserve the original failure.
            }
            throw e;
        }
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static boolean isExcluded(String relative, List<String> patterns) {
        String[] segments = relative.split("/");
        for (String segment : segments) {
            if (DEFAULT_EXCLUDED_SEGMENTS.contains(segment)) {
                return true;
            }
        }
        for (String pattern : patterns) {
            if (pattern != null && matches(pattern, relative, segments)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(String rawPattern, String relative, String[] segments) {
        String pattern = rawPattern.trim().replace('\\', '/');
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        while (pattern.startsWith("/")) {
            pattern = pattern.substring(1);
        }
        while (pattern.endsWith("/")) {
            pattern = pattern.substring(0, pattern.length() - 1);
        }
        if (pattern.isEmpty()) {
            return false;
        }
        if (relative.equals(pattern) || relative.startsWith(pattern + "/")) {
            return true;
        }
        if (pattern.startsWith("**/")) {
            String basenamePattern = pattern.substring(3);
            if (segments.length > 0
                    && segmentMatches(basenamePattern, segments[segments.length - 1])) {
                return true;
            }
        }
        if (pattern.indexOf('/') < 0) {
            for (String segment : segments) {
                if (segmentMatches(pattern, segment)) {
                    return true;
                }
            }
            return false;
        }
        return globMatches(pattern, relative);
    }

    private static boolean segmentMatches(String pattern, String segment) {
        if (hasGlobMeta(pattern)) {
            return globMatches(pattern, segment);
        }
        return pattern.equals(segment);
    }

    private static boolean hasGlobMeta(String pattern) {
        return pattern.indexOf('*') >= 0
                || pattern.indexOf('?') >= 0
                || pattern.indexOf('[') >= 0
                || pattern.indexOf('{') >= 0;
    }

    private static boolean globMatches(String pattern, String value) {
        try {
            return java.nio.file.FileSystems.getDefault()
                    .getPathMatcher("glob:" + pattern)
                    .matches(Path.of(value));
        } catch (RuntimeException e) {
            return false;
        }
    }
}