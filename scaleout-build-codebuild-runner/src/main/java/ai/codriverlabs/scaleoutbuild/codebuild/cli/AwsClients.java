/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.SfnClientBuilder;

/** Region-aware construction of the two AWS clients used by {@code run}. */
final class AwsClients {

    private AwsClients() {
    }

    static S3Client s3(String configuredRegion) {
        S3ClientBuilder builder = S3Client.builder();
        Region region = region(configuredRegion);
        if (region != null) {
            builder.region(region);
        }
        return builder.build();
    }

    static SfnClient sfn(String configuredRegion) {
        SfnClientBuilder builder = SfnClient.builder();
        Region region = region(configuredRegion);
        if (region != null) {
            builder.region(region);
        }
        return builder.build();
    }

    static String regionName(String configuredRegion) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return configuredRegion;
        }
        String env = System.getenv("AWS_REGION");
        if (env == null || env.isBlank()) {
            env = System.getenv("AWS_DEFAULT_REGION");
        }
        return env == null || env.isBlank() ? "us-east-1" : env;
    }

    private static Region region(String configuredRegion) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return Region.of(configuredRegion);
        }
        String env = System.getenv("AWS_REGION");
        if (env == null || env.isBlank()) {
            env = System.getenv("AWS_DEFAULT_REGION");
        }
        return env == null || env.isBlank() ? null : Region.of(env);
    }
}