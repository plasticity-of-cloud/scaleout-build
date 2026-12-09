/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Resolves artifact/report file selections against the job workspace with traversal protection.
 */
public final class WorkspaceFiles {

    private WorkspaceFiles() {
    }

    public record MatchedFile(Path path, String relativePath) {
    }

    public static Path resolveBaseDirectory(Path workspace, String baseDirectory) {
        Path root = workspace.toAbsolutePath().normalize();
        if (baseDirectory == null || baseDirectory.isBlank()) {
            return root;
        }
        Path requested;
        try {
            requested = Path.of(baseDirectory);
        } catch (InvalidPathException e) {
            throw new WorkerException("Invalid base-directory: " + baseDirectory, e);
        }
        if (requested.isAbsolute()) {
            throw new WorkerException("Absolute base-directory is not allowed: " + baseDirectory);
        }
        Path resolved = root.resolve(requested).normalize();
        if (!resolved.startsWith(root)) {
            throw new WorkerException(
                    "base-directory escapes the workspace: " + baseDirectory);
        }
        return resolved;
    }

    public static List<MatchedFile> matchingFiles(Path workspace, String baseDirectory,
            List<String> includePatterns, List<String> excludePatterns) {
        if (includePatterns == null || includePatterns.isEmpty()) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        Path base = resolveBaseDirectory(workspace, baseDirectory);
        if (!Files.exists(base)) {
            return List.of();
        }
        Path realRoot;
        Path realBase;
        try {
            realRoot = root.toRealPath();
            realBase = base.toRealPath();
        } catch (IOException e) {
            throw new WorkerException("Failed to resolve artifact directory: " + base, e);
        }
        if (!realBase.startsWith(realRoot) || !Files.isDirectory(realBase)) {
            throw new WorkerException("base-directory is outside the workspace: " + baseDirectory);
        }

        List<GlobMatcher> includes = compilePatterns(workspace, base, includePatterns);
        List<GlobMatcher> excludes = compilePatterns(workspace, base, excludePatterns);

        Map<String, Path> matches = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(realBase)) {
            for (Path path : walk.sorted().toList()) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                if (Files.isSymbolicLink(path)) {
                    Path realFile;
                    try {
                        realFile = path.toRealPath();
                    } catch (IOException e) {
                        throw new WorkerException("Failed to resolve artifact symlink: " + path, e);
                    }
                    if (!realFile.startsWith(realRoot)) {
                        throw new WorkerException(
                                "Artifact symlink leaves the workspace: " + realBase.relativize(path));
                    }
                }
                String relative = realBase.relativize(path).toString()
                        .replace(path.getFileSystem().getSeparator(), "/");
                if (matchesAny(excludes, relative)) {
                    continue;
                }
                if (matchesAny(includes, relative)) {
                    matches.putIfAbsent(relative, path);
                }
            }
        } catch (IOException e) {
            throw new WorkerException("Failed to walk artifact directory: " + base, e);
        }
        List<MatchedFile> result = new ArrayList<>();
        for (Map.Entry<String, Path> entry : matches.entrySet()) {
            result.add(new MatchedFile(entry.getValue(), entry.getKey()));
        }
        return result;
    }

    private static List<GlobMatcher> compilePatterns(Path workspace, Path base,
            List<String> patterns) {
        if (patterns == null) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        List<GlobMatcher> matchers = new ArrayList<>();
        for (String pattern : patterns) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            String normalized = pattern.replace('\\', '/');
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            Path patternPath;
            try {
                patternPath = Path.of(normalized);
            } catch (InvalidPathException e) {
                throw new WorkerException("Invalid artifact pattern: " + pattern, e);
            }
            if (patternPath.isAbsolute()) {
                throw new WorkerException("Absolute artifact pattern is not allowed: " + pattern);
            }
            for (Path segment : patternPath) {
                if (segment.toString().equals("..")) {
                    throw new WorkerException(
                            "Artifact pattern escapes the workspace: " + pattern);
                }
            }
            Path resolved = base.resolve(patternPath).normalize();
            if (!resolved.startsWith(root)) {
                throw new WorkerException("Artifact pattern escapes the workspace: " + pattern);
            }
            matchers.add(GlobMatcher.compile(normalized));
        }
        return matchers;
    }

    private static boolean matchesAny(List<GlobMatcher> matchers, String relative) {
        for (GlobMatcher matcher : matchers) {
            if (matcher.matches(relative)) {
                return true;
            }
        }
        return false;
    }
}