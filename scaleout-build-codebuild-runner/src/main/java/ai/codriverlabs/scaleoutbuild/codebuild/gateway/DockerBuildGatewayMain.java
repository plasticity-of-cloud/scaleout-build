/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.gateway;

import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;

/** Process entry point used by the gateway container image. */
public final class DockerBuildGatewayMain {

    private DockerBuildGatewayMain() {
    }

    public static void main(String[] args) {
        DockerBuildGateway gateway = null;
        try {
            DockerGatewayConfig config = DockerGatewayConfig.fromEnvironment();
            String token = config.resolveToken();
            DockerSessionStore sessions;
            DockerBackend backend;
            if (config.sessionTable().isBlank()) {
                sessions = new DockerSessionStore.InMemory();
            } else {
                sessions = new DockerSessionStore.DynamoDb(
                        DynamoDbClient.builder()
                                .httpClientBuilder(UrlConnectionHttpClient.builder())
                                .build(),
                        config.sessionTable());
            }
            if (config.localUpstreamUrl().isBlank()) {
                backend = new MicroVmDockerBackend(
                        LambdaMicrovmsClient.builder()
                                .httpClientBuilder(UrlConnectionHttpClient.builder())
                                .build(),
                        sessions,
                        config);
            } else {
                backend = new StaticDockerBackend(
                        config.localUpstreamUrl(),
                        config.maxSessionSeconds(),
                        config.idleSessionSeconds());
            }
            gateway = new DockerBuildGateway(config, token, sessions, backend);
            gateway.start();
            DockerBuildGateway running = gateway;
            Runtime.getRuntime().addShutdownHook(new Thread(running::close,
                    "docker-gateway-shutdown"));
            gateway.await();
        } catch (Throwable t) {
            System.err.println("Docker build gateway failed: " + t.getMessage());
            t.printStackTrace(System.err);
            if (gateway != null) {
                gateway.close();
            }
            System.exit(1);
        }
    }
}