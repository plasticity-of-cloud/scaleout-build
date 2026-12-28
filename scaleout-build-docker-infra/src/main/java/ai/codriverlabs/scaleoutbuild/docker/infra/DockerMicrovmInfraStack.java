/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.docker.infra;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import software.amazon.awscdk.CfnOutput;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.services.dynamodb.Attribute;
import software.amazon.awscdk.services.dynamodb.AttributeType;
import software.amazon.awscdk.services.dynamodb.BillingMode;
import software.amazon.awscdk.services.dynamodb.Table;
import software.amazon.awscdk.services.dynamodb.PointInTimeRecoverySpecification;
import software.amazon.awscdk.services.iam.Effect;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.iam.Role;
import software.amazon.awscdk.services.iam.ServicePrincipal;
import software.amazon.awscdk.services.lambda.Architecture;
import software.amazon.awscdk.services.lambda.Code;
import software.amazon.awscdk.services.lambda.Function;
import software.amazon.awscdk.services.lambda.Runtime;
import software.amazon.awscdk.services.logs.LogGroup;
import software.amazon.awscdk.services.logs.RetentionDays;
import software.amazon.awscdk.services.s3.BlockPublicAccess;
import software.amazon.awscdk.services.s3.Bucket;
import software.constructs.Construct;

/**
 * Standalone infrastructure for interactive remote Docker clients backed by Lambda MicroVMs.
 *
 * <p>The stack is intentionally independent of the scaleout-build control-plane stack. Docker
 * clients invoke one IAM-protected Lambda function, then connect directly to their own MicroVM's
 * authenticated HTTP ingress through a loopback proxy. No Function URL, public Docker endpoint,
 * load balancer, or shared Docker daemon is created.
 *
 * <p>Deploy in two steps. Without {@code dockerMicrovmImageArn}, the stack creates the artifact
 * bucket and image-build role and outputs them. Build an image with the session module script,
 * then redeploy with {@code dockerMicrovmImageArn} and {@code dockerMicrovmImageVersion}; only
 * then are the session function and its runtime resources created.
 */
public final class DockerMicrovmInfraStack extends Stack {

    private static final String NAME = "scaleout-build-docker";

    public DockerMicrovmInfraStack(Construct scope, String id, StackProps properties) {
        super(scope, id, properties);

        LogGroup logGroup = LogGroup.Builder.create(this, "DockerMicrovmLogGroup")
                .logGroupName("/scaleout-build/docker-microvm")
                .retention(RetentionDays.ONE_WEEK)
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();
        Bucket artifacts = Bucket.Builder.create(this, "DockerMicrovmArtifacts")
                .bucketName(String.format("scaleout-build-docker-microvm-artifacts-%s-%s",
                        getAccount(), getRegion()))
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .enforceSsl(true)
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();

        Role imageBuildRole = microvmRole("DockerMicrovmImageBuildRole",
                "Build role for scaleout-build Docker MicroVM images");
        artifacts.grantRead(imageBuildRole);
        logGroup.grantWrite(imageBuildRole);
        output("DockerMicrovmImageBuildRoleArn", imageBuildRole.getRoleArn(),
                "Role supplied to create-microvm-image.sh");
        output("DockerMicrovmArtifactsBucketName", artifacts.getBucketName(),
                "Bucket supplied to create-microvm-image.sh");

        String imageArn = context("dockerMicrovmImageArn");
        String imageVersion = context("dockerMicrovmImageVersion");
        if (imageArn.isBlank() && imageVersion.isBlank()) {
            return;
        }
        if (imageArn.isBlank() || imageVersion.isBlank()) {
            throw new IllegalArgumentException(
                    "dockerMicrovmImageArn and dockerMicrovmImageVersion must be supplied together");
        }

        int maximumSeconds = integerContext("dockerSessionMaximumSeconds", 7200, 60, 7200);
        String egressConnectorArn = context("dockerMicrovmVpcEgressConnectorArn");
        String sessionJar = contextOrDefault("dockerSessionJar",
                "../scaleout-build-docker-session/target/docker-session.jar");
        String ingressConnectorArn = String.format(
                "arn:aws:lambda:%s:aws:network-connector:aws-network-connector:HTTP_INGRESS", getRegion());

        Table sessions = Table.Builder.create(this, "DockerSessions")
                .tableName(NAME + "-sessions")
                .partitionKey(Attribute.builder().name("sessionId").type(AttributeType.STRING).build())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .timeToLiveAttribute("ttl")
                .pointInTimeRecoverySpecification(PointInTimeRecoverySpecification.builder()
                        .pointInTimeRecoveryEnabled(true).build())
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();

        Role executionRole = microvmRole("DockerMicrovmExecutionRole",
                "Minimal runtime role for scaleout-build Docker MicroVMs");
        logGroup.grantWrite(executionRole);
        grantEcrPush(executionRole, csvContext("dockerEcrRepositoryArns"));

        Role sessionRole = Role.Builder.create(this, "DockerSessionFunctionRole")
                .assumedBy(new ServicePrincipal("lambda.amazonaws.com"))
                .description("Creates and closes scaleout-build Docker MicroVM sessions")
                .build();
        sessions.grantReadWriteData(sessionRole);
        logGroup.grantWrite(sessionRole);
        sessionRole.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .actions(List.of("lambda:RunMicrovm")).resources(List.of(imageArn)).build());
        sessionRole.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                // MicroVM IDs, not image ARNs, are the input to these operations.
                .actions(List.of("lambda:GetMicrovm", "lambda:TerminateMicrovm",
                        "lambda:CreateMicrovmAuthToken"))
                .resources(List.of("*")).build());
        sessionRole.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .actions(List.of("iam:PassRole")).resources(List.of(executionRole.getRoleArn()))
                .conditions(Map.of("StringEquals", Map.of("iam:PassedToService", "lambda.amazonaws.com")))
                .build());
        List<String> connectors = new ArrayList<>(List.of(ingressConnectorArn));
        if (!egressConnectorArn.isBlank()) {
            connectors.add(egressConnectorArn);
        }
        sessionRole.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .actions(List.of("lambda:PassNetworkConnector")).resources(connectors).build());

        Function sessionFunction = Function.Builder.create(this, "DockerSessionFunction")
                .functionName(NAME + "-session")
                .runtime(Runtime.JAVA_25)
                .architecture(Architecture.ARM_64)
                .handler("ai.codriverlabs.scaleoutbuild.dockersession.DockerSessionHandler::handleRequest")
                .code(Code.fromAsset(sessionJar))
                .memorySize(512)
                .timeout(Duration.seconds(60))
                .role(sessionRole)
                .logGroup(logGroup)
                .environment(Map.of(
                        "SCALEOUT_DOCKER_SESSION_TABLE", sessions.getTableName(),
                        "SCALEOUT_DOCKER_MICROVM_IMAGE_ARN", imageArn,
                        "SCALEOUT_DOCKER_MICROVM_IMAGE_VERSION", imageVersion,
                        "SCALEOUT_DOCKER_MICROVM_EXECUTION_ROLE_ARN", executionRole.getRoleArn(),
                        "SCALEOUT_DOCKER_MICROVM_HTTP_INGRESS_ARN", ingressConnectorArn,
                        "SCALEOUT_DOCKER_MICROVM_VPC_EGRESS_CONNECTOR_ARN", egressConnectorArn,
                        "SCALEOUT_DOCKER_MICROVM_LOG_GROUP", logGroup.getLogGroupName(),
                        "SCALEOUT_DOCKER_SESSION_MAX_SECONDS", Integer.toString(maximumSeconds)))
                .build();
        output("DockerSessionFunctionArn", sessionFunction.getFunctionArn(),
                "Grant callers lambda:InvokeFunction on this IAM-only function");
        output("DockerMicrovmExecutionRoleArn", executionRole.getRoleArn(),
                "Runtime role used by Docker MicroVMs");
    }

    private Role microvmRole(String id, String description) {
        Role role = Role.Builder.create(this, id).assumedBy(new ServicePrincipal("lambda.amazonaws.com"))
                .description(description).build();
        // Lambda MicroVM build and execution roles require TagSession as well as AssumeRole.
        role.getAssumeRolePolicy().addStatements(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .principals(List.of(new ServicePrincipal("lambda.amazonaws.com")))
                .actions(List.of("sts:TagSession")).build());
        return role;
    }

    private void grantEcrPush(Role role, List<String> repositories) {
        if (repositories.isEmpty()) {
            return;
        }
        role.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .actions(List.of("ecr:GetAuthorizationToken")).resources(List.of("*")).build());
        role.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .actions(List.of("ecr:BatchCheckLayerAvailability", "ecr:CompleteLayerUpload",
                        "ecr:InitiateLayerUpload", "ecr:PutImage", "ecr:UploadLayerPart"))
                .resources(repositories).build());
    }

    private void output(String id, String value, String description) {
        CfnOutput.Builder.create(this, id).value(value).description(description).build();
    }

    private String context(String key) {
        Object value = getNode().tryGetContext(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private String contextOrDefault(String key, String defaultValue) {
        String value = context(key);
        return value.isBlank() ? defaultValue : value;
    }

    private List<String> csvContext(String key) {
        String value = context(key);
        if (value.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(value.split(",")).map(String::trim)
                .filter(part -> !part.isBlank()).toList();
    }

    private int integerContext(String key, int defaultValue, int minimum, int maximum) {
        String value = context(key);
        int parsed = value.isBlank() ? defaultValue : Integer.parseInt(value);
        if (parsed < minimum || parsed > maximum) {
            throw new IllegalArgumentException(key + " must be between " + minimum + " and " + maximum);
        }
        return parsed;
    }
}
