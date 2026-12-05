/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.plan.ArtifactPlan;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** Collects primary and secondary artifacts into the run's S3 namespace. */
public final class ArtifactCollector {

    private ArtifactCollector() {
    }

    public record CollectionResult(List<String> keys, List<String> errors) {
        public CollectionResult {
            keys = keys == null ? List.of() : List.copyOf(keys);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    public static CollectionResult collect(S3Client s3, String bucket, String runId,
            ExecutionPlan plan, Path workspace) {
        List<String> keys = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        String prefix = plan.artifactPrefix() + "/";

        if (plan.artifacts() != null) {
            collectOne(s3, bucket, prefix, plan.artifacts(), "primary", workspace, keys, errors);
        }
        List<ArtifactPlan> secondary = plan.secondaryArtifacts();
        for (int i = 0; i < secondary.size(); i++) {
            ArtifactPlan artifact = secondary.get(i);
            String fallback = "secondary-" + (i + 1);
            collectOne(s3, bucket, prefix, artifact, fallback, workspace, keys, errors);
        }
        return new CollectionResult(keys, errors);
    }

    private static void collectOne(S3Client s3, String bucket, String prefix, ArtifactPlan artifact,
            String fallbackIdentifier, Path workspace, List<String> keys, List<String> errors) {
        String identifier = S3Keys.safeSegment(artifact.identifier() == null
                || artifact.identifier().isBlank() ? fallbackIdentifier : artifact.identifier());
        List<WorkspaceFiles.MatchedFile> files;
        try {
            files = WorkspaceFiles.matchingFiles(workspace, artifact.baseDirectory(),
                    artifact.files(), artifact.excludePaths());
        } catch (RuntimeException e) {
            errors.add("artifact " + identifier + ": " + e.getMessage());
            return;
        }
        for (WorkspaceFiles.MatchedFile file : files) {
            String relative = artifact.discardPaths()
                    ? file.path().getFileName().toString() : file.relativePath();
            String key = prefix + identifier + "/" + relative;
            try {
                s3.putObject(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .build(), RequestBody.fromFile(file.path()));
                keys.add(key);
                WorkerLog.info("Uploaded artifact s3://" + bucket + "/" + key);
            } catch (RuntimeException e) {
                errors.add("artifact " + identifier + " (" + relative + "): " + e.getMessage());
            }
        }
    }
}