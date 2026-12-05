/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * Writes the worker's terminal status document.
 *
 * <p>The JSON is first written to a unique temporary key and then copied onto
 * {@code runs/<runId>/status/<jobId>.json}. S3 copy is atomic with respect to readers, so a
 * concurrent control-plane poll sees either the previous state or the complete document, never a
 * partially written one.
 */
public final class StatusWriter {

    private static final ObjectMapper MAPPER = Json.jsonMapper();

    private StatusWriter() {
    }

    public static String statusKey(String runId, String jobId) {
        return statusKey("runs", runId, jobId);
    }

    public static String statusKey(String storagePrefix, String runId, String jobId) {
        String prefix = storagePrefix == null || storagePrefix.isBlank() ? "runs" : storagePrefix;
        while (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix + "/" + S3Keys.safeSegment(runId) + "/status/"
                + S3Keys.safeSegment(jobId) + ".json";
    }

    public static void write(S3Client s3, String bucket, String runId, String jobId,
            JobStatus status) {
        write(s3, bucket, "runs", runId, jobId, status);
    }

    public static void write(S3Client s3, String bucket, String storagePrefix, String runId,
            String jobId, JobStatus status) {
        String key = statusKey(storagePrefix, runId, jobId);
        String temporaryKey = key + ".tmp-" + UUID.randomUUID();
        try {
            byte[] json = MAPPER.writeValueAsBytes(status);
            s3.putObject(PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(temporaryKey)
                    .contentType("application/json")
                    .build(), RequestBody.fromBytes(json));
            s3.copyObject(CopyObjectRequest.builder()
                    .sourceBucket(bucket)
                    .sourceKey(temporaryKey)
                    .destinationBucket(bucket)
                    .destinationKey(key)
                    .build());
            WorkerLog.info("Wrote status.json to s3://" + bucket + "/" + key);
        } catch (Exception e) {
            throw new WorkerException("Failed to write status.json to s3://" + bucket + "/" + key
                    + ": " + e.getMessage(), e);
        } finally {
            try {
                s3.deleteObject(DeleteObjectRequest.builder()
                        .bucket(bucket)
                        .key(temporaryKey)
                        .build());
            } catch (RuntimeException ignored) {
                // A stale temporary object does not affect the atomic status key.
            }
        }
    }
}