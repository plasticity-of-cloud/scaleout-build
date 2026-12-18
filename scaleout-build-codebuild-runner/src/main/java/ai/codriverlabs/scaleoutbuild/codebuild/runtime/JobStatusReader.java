/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

import ai.codriverlabs.scaleoutbuild.codebuild.JobRecord;
import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Reads the worker-authored, authoritative status document. */
final class JobStatusReader {

    private static final Logger LOG = LoggerFactory.getLogger(JobStatusReader.class);

    private final S3Client s3;
    private final RuntimeConfig config;
    private final ObjectMapper mapper;

    JobStatusReader(S3Client s3, RuntimeConfig config, ObjectMapper mapper) {
        this.s3 = s3;
        this.config = config;
        this.mapper = mapper == null ? Json.jsonMapper() : mapper;
    }

    Optional<JobStatus> read(JobRecord record) {
        String key = RunnerPaths.statusKeyFromPlanKey(
                record.planKey(), record.runId(), record.jobId());
        Set<String> buckets = new LinkedHashSet<>();
        if (config.bucket() != null && !config.bucket().isBlank()) {
            buckets.add(config.bucket());
        }
        if (record.planBucket() != null && !record.planBucket().isBlank()) {
            buckets.add(record.planBucket());
        }
        for (String bucket : buckets) {
            Optional<JobStatus> status = read(bucket, key, record.runId(), record.jobId());
            if (status.isPresent()) {
                return status;
            }
        }
        return Optional.empty();
    }

    private Optional<JobStatus> read(String bucket, String key, String runId, String jobId) {
        try {
            byte[] json = s3.getObjectAsBytes(GetObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .build())
                    .asByteArray();
            JobStatus status = mapper.readValue(json, JobStatus.class);
            if (status.runId() != null && !status.runId().equals(runId)) {
                LOG.warn("Ignoring status document s3://{}/{}: runId {} does not match {}",
                        bucket, key, status.runId(), runId);
                return Optional.empty();
            }
            if (status.jobId() != null && !status.jobId().equals(jobId)) {
                LOG.warn("Ignoring status document s3://{}/{}: jobId {} does not match {}",
                        bucket, key, status.jobId(), jobId);
                return Optional.empty();
            }
            return Optional.of(status);
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw new RunnerJobException("Failed to read worker status s3://" + bucket + "/"
                    + key + ": " + e.getMessage(), e);
        } catch (Exception e) {
            LOG.warn("Ignoring malformed worker status s3://{}/{}: {}",
                    bucket, key, e.getMessage());
            return Optional.empty();
        }
    }
}