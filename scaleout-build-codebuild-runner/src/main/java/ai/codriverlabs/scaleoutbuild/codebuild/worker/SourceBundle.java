/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

/** Downloads, verifies and safely extracts the plan's source bundle. */
public final class SourceBundle {

    private SourceBundle() {
    }

    public static void downloadAndExtract(S3Client s3, ExecutionPlan plan, Path sourceDirectory)
            throws IOException {
        ExecutionPlan.Source source = plan.source();
        if (source == null || source.bucket() == null || source.bucket().isBlank()
                || source.key() == null || source.key().isBlank()) {
            WorkerLog.warn("Plan has no source bundle; using an empty workspace");
            Files.createDirectories(sourceDirectory);
            return;
        }
        Path parent = sourceDirectory.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path archive = Files.createTempFile(parent, "source-", ".zip");
        try {
            WorkerLog.info("Downloading source from s3://" + source.bucket() + "/" + source.key());
            Files.deleteIfExists(archive);
            s3.getObject(GetObjectRequest.builder()
                    .bucket(source.bucket())
                    .key(source.key())
                    .build(), archive);
            verifyDigest(archive, source.sha256());
            WorkerLog.info("Extracting source into " + sourceDirectory);
            ZipExtractor.extract(archive, sourceDirectory);
        } finally {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException ignored) {
                // Best-effort cleanup of the temporary archive.
            }
        }
    }

    private static void verifyDigest(Path archive, String expectedSha256) {
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            throw new WorkerException("Plan source SHA-256 digest is required");
        }
        String expected = expectedSha256.trim().toLowerCase(java.util.Locale.ROOT);
        if (expected.startsWith("sha256:")) {
            expected = expected.substring("sha256:".length());
        }
        String actual = sha256(archive);
        if (!actual.equals(expected)) {
            throw new WorkerException("Source SHA-256 mismatch: expected " + expected
                    + " but downloaded " + actual);
        }
        WorkerLog.info("Source SHA-256 verified: " + actual);
    }

    private static String sha256(Path file) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        } catch (IOException e) {
            throw new WorkerException("Failed to read source archive for hashing: " + file, e);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}