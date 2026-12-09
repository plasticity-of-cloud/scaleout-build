/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

/** Parsed {@code s3://bucket/key} location. */
public record S3Uris(String bucket, String key) {

    public static S3Uris parse(String uri) {
        if (uri == null || uri.isBlank()) {
            throw new WorkerException("S3 URI is required");
        }
        String value = uri.trim();
        if (!value.startsWith("s3://")) {
            throw new WorkerException("Not an S3 URI: " + value);
        }
        String rest = value.substring("s3://".length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1) {
            throw new WorkerException("S3 URI must include a bucket and key: " + value);
        }
        return new S3Uris(rest.substring(0, slash), rest.substring(slash + 1));
    }

    public String uri() {
        return "s3://" + bucket + "/" + key;
    }
}