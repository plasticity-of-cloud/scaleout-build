/*
 * Copyright © 2026 Plasticity.Cloud Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.docker.infra;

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
import software.amazon.awscdk.services.lambda.FunctionUrl;
import software.amazon.awscdk.services.lambda.FunctionUrlAuthType;
import software.amazon.awscdk.services.lambda.FunctionUrlOptions;
import software.amazon.awscdk.services.lambda.InvokeMode;
import software.amazon.awscdk.services.lambda.LayerVersion;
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
    private static final String LWA_LAYER_ACCOUNT = "753240598075";
    private static final String LWA_LAYER_VERSION = "30"; // v1.1.0; shared with the main control plane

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
        // Registry credentials are supplied through Docker's normal registry-auth request by the
        // caller, exactly as they are for any remote Docker daemon. The MicroVM role is not given
        // ECR permissions.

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
        List<String> connectors = new ArrayList<>(List.of(
                String.format("arn:aws:lambda:%s:aws:network-connector:aws-network-connector:INTERNET_EGRESS",
                        getRegion()),
                ingressConnectorArn));
        if (!egressConnectorArn.isBlank()) {
            connectors.add(egressConnectorArn);
        }
        sessionRole.addToPolicy(PolicyStatement.Builder.create().effect(Effect.ALLOW)
                .actions(List.of("lambda:PassNetworkConnector")).resources(connectors).build());

        Function sessionFunction = Function.Builder.create(this, "DockerSessionFunction")
                .functionName(NAME + "-session")
                .runtime(Runtime.JAVA_25)
                .architecture(Architecture.ARM_64)
                .handler("cloud.plasticity.scaleoutbuild.dockersession.DockerSessionHandler::handleRequest")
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

        String controlPlaneZip = contextOrDefault("dockerControlPlaneZip",
                "../scaleout-build-docker-session-control-plane/target/docker-control-plane-jvm.zip");
        String lwaLayerArn = String.format("arn:aws:lambda:%s:%s:layer:LambdaAdapterLayerArm64:%s",
                getRegion(), LWA_LAYER_ACCOUNT, LWA_LAYER_VERSION);
        Function controlPlane = Function.Builder.create(this, "DockerControlPlaneFunction")
                .functionName(NAME + "-control-plane")
                .runtime(Runtime.JAVA_25)
                .architecture(Architecture.ARM_64)
                .handler("run.sh")
                .code(Code.fromAsset(controlPlaneZip))
                .layers(List.of(LayerVersion.fromLayerVersionArn(this, "DockerControlPlaneWebAdapter", lwaLayerArn)))
                .memorySize(512)
                .timeout(Duration.seconds(60))
                .role(sessionRole)
                .logGroup(logGroup)
                .environment(Map.ofEntries(
                        Map.entry("SCALEOUT_DOCKER_SESSION_TABLE", sessions.getTableName()),
                        Map.entry("SCALEOUT_DOCKER_MICROVM_IMAGE_ARN", imageArn),
                        Map.entry("SCALEOUT_DOCKER_MICROVM_IMAGE_VERSION", imageVersion),
                        Map.entry("SCALEOUT_DOCKER_MICROVM_EXECUTION_ROLE_ARN", executionRole.getRoleArn()),
                        Map.entry("SCALEOUT_DOCKER_MICROVM_HTTP_INGRESS_ARN", ingressConnectorArn),
                        Map.entry("SCALEOUT_DOCKER_MICROVM_VPC_EGRESS_CONNECTOR_ARN", egressConnectorArn),
                        Map.entry("SCALEOUT_DOCKER_MICROVM_LOG_GROUP", logGroup.getLogGroupName()),
                        Map.entry("SCALEOUT_DOCKER_IDLE_SUSPEND_SECONDS", "60"),
                        Map.entry("SCALEOUT_DOCKER_SUSPENDED_RETENTION_SECONDS", "60"),
                        Map.entry("SCALEOUT_DOCKER_MAXIMUM_LIFETIME_SECONDS", "28800"),
                        Map.entry("AWS_LWA_INVOKE_MODE", "response_stream"),
                        Map.entry("AWS_LAMBDA_EXEC_WRAPPER", "/opt/bootstrap"),
                        Map.entry("READINESS_CHECK_PATH", "/q/health/ready"),
                        Map.entry("PORT", "8080")))
                .build();
        FunctionUrl controlPlaneUrl = controlPlane.addFunctionUrl(FunctionUrlOptions.builder()
                .authType(FunctionUrlAuthType.AWS_IAM)
                .invokeMode(InvokeMode.RESPONSE_STREAM)
                .build());

        output("DockerSessionFunctionArn", sessionFunction.getFunctionArn(),
                "Deprecated direct-invocation endpoint; grant callers lambda:InvokeFunction only during migration");
        output("DockerControlPlaneFunctionUrl", controlPlaneUrl.getUrl(),
                "AWS_IAM Function URL for typed Docker lease API requests signed with SigV4");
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

    private int integerContext(String key, int defaultValue, int minimum, int maximum) {
        String value = context(key);
        int parsed = value.isBlank() ? defaultValue : Integer.parseInt(value);
        if (parsed < minimum || parsed > maximum) {
            throw new IllegalArgumentException(key + " must be between " + minimum + " and " + maximum);
        }
        return parsed;
    }
}
