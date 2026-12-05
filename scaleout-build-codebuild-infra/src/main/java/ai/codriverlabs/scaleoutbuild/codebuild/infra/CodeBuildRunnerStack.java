/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.infra;

import ai.codriverlabs.scaleoutbuild.codebuild.asl.StepFunctionsRenderer;
import ai.codriverlabs.scaleoutbuild.codebuild.asl.StepFunctionsRendererImpl;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import software.amazon.awscdk.CfnOutput;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.services.dynamodb.Attribute;
import software.amazon.awscdk.services.dynamodb.AttributeType;
import software.amazon.awscdk.services.dynamodb.BillingMode;
import software.amazon.awscdk.services.dynamodb.PointInTimeRecoverySpecification;
import software.amazon.awscdk.services.dynamodb.Table;
import software.amazon.awscdk.services.ec2.IpAddresses;
import software.amazon.awscdk.services.ec2.Peer;
import software.amazon.awscdk.services.ec2.Port;
import software.amazon.awscdk.services.ec2.SecurityGroup;
import software.amazon.awscdk.services.ec2.SubnetConfiguration;
import software.amazon.awscdk.services.ec2.SubnetSelection;
import software.amazon.awscdk.services.ec2.SubnetType;
import software.amazon.awscdk.services.ec2.Vpc;
import software.amazon.awscdk.services.ecr.assets.DockerImageAsset;
import software.amazon.awscdk.services.ecr.assets.Platform;
import software.amazon.awscdk.services.ecs.AwsLogDriverProps;
import software.amazon.awscdk.services.ecs.Cluster;
import software.amazon.awscdk.services.ecs.ContainerDefinitionOptions;
import software.amazon.awscdk.services.ecs.ContainerImage;
import software.amazon.awscdk.services.ecs.ContainerInsights;
import software.amazon.awscdk.services.ecs.CpuArchitecture;
import software.amazon.awscdk.services.ecs.FargateService;
import software.amazon.awscdk.services.ecs.FargateTaskDefinition;
import software.amazon.awscdk.services.ecs.LogDriver;
import software.amazon.awscdk.services.ecs.OperatingSystemFamily;
import software.amazon.awscdk.services.ecs.PortMapping;
import software.amazon.awscdk.services.ecs.RuntimePlatform;
import software.amazon.awscdk.services.elasticloadbalancingv2.HealthCheck;
import software.amazon.awscdk.services.elasticloadbalancingv2.ListenerCertificate;
import software.amazon.awscdk.services.elasticloadbalancingv2.NetworkListener;
import software.amazon.awscdk.services.elasticloadbalancingv2.NetworkLoadBalancer;
import software.amazon.awscdk.services.elasticloadbalancingv2.NetworkTargetGroup;
import software.amazon.awscdk.services.elasticloadbalancingv2.Protocol;
import software.amazon.awscdk.services.elasticloadbalancingv2.SslPolicy;
import software.amazon.awscdk.services.elasticloadbalancingv2.TargetType;
import software.amazon.awscdk.services.events.Rule;
import software.amazon.awscdk.services.events.RuleTargetInput;
import software.amazon.awscdk.services.events.Schedule;
import software.amazon.awscdk.services.events.targets.LambdaFunction;
import software.amazon.awscdk.services.iam.Effect;
import software.amazon.awscdk.services.iam.ManagedPolicy;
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
import software.amazon.awscdk.services.s3.BucketEncryption;
import software.amazon.awscdk.services.secretsmanager.Secret;
import software.amazon.awscdk.services.secretsmanager.SecretStringGenerator;
import software.amazon.awscdk.services.stepfunctions.DefinitionBody;
import software.amazon.awscdk.services.stepfunctions.StateMachine;
import software.amazon.awscdk.services.stepfunctions.StateMachineType;
import software.constructs.Construct;

/**
 * The CodeBuild-compatible runner's complete, independent stack.
 *
 * <h2>Independence from the native-build control plane</h2>
 *
 * Nothing here is shared with {@code ScaleoutBuildControlPlane}: the bucket, table, VPC, ECS
 * cluster, task roles, log group and state machine all belong to this stack. That is a security
 * boundary, not just tidiness. A CodeBuild buildspec is caller-controlled shell, so the runner's
 * credentials must never be able to mutate native-build state, and a compromise of one execution
 * model must not hand an attacker the other.
 *
 * <h2>Backend placement</h2>
 *
 * The stack provisions both data planes. The runner Lambda decides per job whether to call
 * {@code ecs:RunTask} (Fargate) or {@code lambda-microvms:RunMicrovm} (MicroVM), using the
 * deployment configuration below. It never accepts a cluster, task definition, role, bucket or
 * image from the caller.
 */
public class CodeBuildRunnerStack extends Stack {

    /** Stable prefix for every resource name in this stack. */
    public static final String RUNNER_NAME = "scaleout-codebuild-runner";

    /** Worker/Lambda log group, matching runner.json's logs.groupName default in the design. */
    public static final String LOG_GROUP_NAME = "/scaleout-codebuild/runner";

    /** Key prefix for plans, sources, workspaces, status, artifacts and reports. */
    public static final String ARTIFACT_PREFIX = "runs";

    /* Environment contract with the runner runtime. Keep these names stable: the runtime reads
     * them rather than re-deriving deployment topology. The same values are also exposed as
     * CloudFormation outputs for operators and for the CLI's run command. */
    public static final String ENV_BUCKET = "SCALEOUT_RUNNER_BUCKET";
    public static final String ENV_TABLE = "SCALEOUT_RUNNER_TABLE";
    public static final String ENV_CLUSTER_ARN = "SCALEOUT_RUNNER_CLUSTER_ARN";
    public static final String ENV_TASK_DEFINITION_ARN = "SCALEOUT_RUNNER_TASK_DEFINITION";
    public static final String ENV_SUBNET_IDS = "SCALEOUT_RUNNER_SUBNETS";
    public static final String ENV_SECURITY_GROUP_IDS = "SCALEOUT_RUNNER_SECURITY_GROUPS";
    public static final String ENV_TASK_ROLE_ARN = "SCALEOUT_RUNNER_TASK_ROLE_ARN";
    public static final String ENV_EXECUTION_ROLE_ARN = "SCALEOUT_RUNNER_EXECUTION_ROLE_ARN";
    public static final String ENV_LOG_GROUP_NAME = "SCALEOUT_RUNNER_LOG_GROUP";
    public static final String ENV_CONTAINER_NAME = "SCALEOUT_RUNNER_CONTAINER_NAME";
    public static final String ENV_ARTIFACT_PREFIX = "SCALEOUT_RUNNER_ARTIFACT_PREFIX";
    public static final String ENV_ASSIGN_PUBLIC_IP = "SCALEOUT_RUNNER_ASSIGN_PUBLIC_IP";
    public static final String ENV_HEARTBEAT_TIMEOUT_SECONDS =
            "SCALEOUT_RUNNER_HEARTBEAT_TIMEOUT_SECONDS";
    public static final String ENV_CLEANUP_GRACE_SECONDS = "SCALEOUT_RUNNER_CLEANUP_GRACE_SECONDS";
    public static final String ENV_DEFAULT_TIMEOUT_MINUTES =
            "SCALEOUT_RUNNER_DEFAULT_TIMEOUT_MINUTES";
    public static final String ENV_MICROVM_IMAGE_ARN = "SCALEOUT_RUNNER_MICROVM_IMAGE_ARN";
    public static final String ENV_MICROVM_IMAGE_VERSION = "SCALEOUT_RUNNER_MICROVM_IMAGE_VERSION";
    public static final String ENV_MICROVM_EXECUTION_ROLE_ARN =
            "SCALEOUT_RUNNER_MICROVM_EXECUTION_ROLE_ARN";
    public static final String ENV_MICROVM_VPC_EGRESS_CONNECTOR_ARN =
            "SCALEOUT_RUNNER_MICROVM_VPC_EGRESS_CONNECTOR_ARN";

    public CodeBuildRunnerStack(Construct scope, String id, StackProps props) {
        super(scope, id, props);

        String handler = context("runnerHandler",
                "ai.codriverlabs.scaleoutbuild.codebuild.runtime.RunnerJobHandler::handleRequest");
        boolean arm64 = "arm64".equalsIgnoreCase(context("runnerArchitecture", "x86_64"));
        int fargateCpu = intContext("fargateCpu", 2048);
        int fargateMemoryMiB = intContext("fargateMemoryMiB", 4096);
        int fargateEphemeralGiB = intContext("fargateEphemeralGiB", 50);
        int lambdaMemoryMiB = intContext("runnerLambdaMemoryMiB", 1024);
        int lambdaTimeoutSeconds = intContext("runnerLambdaTimeoutSeconds", 300);
        int heartbeatTimeoutSeconds = intContext("heartbeatTimeoutSeconds", 1800);
        int cleanupGraceSeconds = intContext("cleanupGraceSeconds", 600);
        int defaultTimeoutMinutes = intContext("defaultTimeoutMinutes", 60);
        boolean assignPublicIp = Boolean.parseBoolean(context("assignPublicIp", "true"));
        String configuredImage = context("runnerImage", "");
        String runnerJar = context("runnerJar",
                "../scaleout-build-codebuild-runner/target/scaleout-build-codebuild-runner.jar");

        // --- Data plane -----------------------------------------------------------------------

        /*
         * Public subnets only and no NAT gateway, same reasoning as the native-build data plane:
         * build tasks pull from ECR/S3 and write logs over the internet, and a NAT gateway would
         * cost more than the builds. This requires assignPublicIp on RunTask; the runtime is told
         * that through SCALEOUT_RUNNER_ASSIGN_PUBLIC_IP rather than discovering it.
         */
        Vpc vpc = Vpc.Builder.create(this, "Vpc")
                .ipAddresses(IpAddresses.cidr("10.42.0.0/16"))
                .maxAzs(2)
                .natGateways(0)
                .subnetConfiguration(List.of(SubnetConfiguration.builder()
                        .name("public")
                        .subnetType(SubnetType.PUBLIC)
                        .cidrMask(24)
                        .build()))
                .enableDnsHostnames(true)
                .enableDnsSupport(true)
                .build();

        // No inbound rules at all: a worker never accepts connections. Egress-only is also what
        // makes the Fargate data plane safe to share across untrusted pull-request builds.
        SecurityGroup taskSecurityGroup = SecurityGroup.Builder.create(this, "TaskSecurityGroup")
                .vpc(vpc)
                .description("CodeBuild-compatible runner tasks: egress only")
                .allowAllOutbound(true)
                .build();
        // Deliberately no addIngressRule call: the security group has no inbound rules.

        /*
         * RETAIN: this bucket holds source bundles, plans, workspace snapshots, artifacts and
         * reports. A stack teardown must not silently discard them. Fixed name for the same
         * operational reason as the native stack's staging bucket; account and region are part of
         * the name, so regions remain independent.
         */
        Bucket runnerBucket = Bucket.Builder.create(this, "RunnerBucket")
                .bucketName(String.format("scaleout-codebuild-runner-%s-%s",
                        this.getAccount(), this.getRegion()))
                .versioned(true)
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .encryption(BucketEncryption.S3_MANAGED)
                .enforceSsl(true)
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();

        /*
         * runId is the partition key and jobId the sort key, exactly as the design's data model
         * specifies. ttl is epoch seconds; the runtime writes a 14-day expiry for terminal records.
         */
        Table runsTable = Table.Builder.create(this, "RunsTable")
                .tableName("scaleout-codebuild-runs")
                .partitionKey(Attribute.builder().name("runId").type(AttributeType.STRING).build())
                .sortKey(Attribute.builder().name("jobId").type(AttributeType.STRING).build())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .timeToLiveAttribute("ttl")
                .pointInTimeRecoverySpecification(PointInTimeRecoverySpecification.builder()
                        .pointInTimeRecoveryEnabled(true)
                        .build())
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();

        LogGroup runnerLogGroup = LogGroup.Builder.create(this, "RunnerLogGroup")
                .logGroupName(LOG_GROUP_NAME)
                .retention(RetentionDays.ONE_MONTH)
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();

        Cluster cluster = Cluster.Builder.create(this, "Cluster")
                .clusterName(RUNNER_NAME)
                .vpc(vpc)
                .containerInsightsV2(ContainerInsights.ENABLED)
                // Both providers must be associated even if the runtime uses only FARGATE today:
                // ECS rejects a capacityProviderStrategy naming an unassociated provider.
                .enableFargateCapacityProviders(true)
                .build();

        // --- Roles ----------------------------------------------------------------------------

        Role executionRole = Role.Builder.create(this, "TaskExecutionRole")
                .assumedBy(new ServicePrincipal("ecs-tasks.amazonaws.com"))
                .managedPolicies(List.of(ManagedPolicy.fromAwsManagedPolicyName(
                        "service-role/AmazonECSTaskExecutionRolePolicy")))
                .build();

        Role taskRole = Role.Builder.create(this, "TaskRole")
                .assumedBy(new ServicePrincipal("ecs-tasks.amazonaws.com"))
                .build();

        // The worker's data-plane permissions: read the plan/source/workspace, write status,
        // artifacts and reports. No delete, no infrastructure mutation, no ability to start jobs.
        grantRunDataAccess(taskRole, runnerBucket);
        grantSecretReads(taskRole);
        runnerLogGroup.grant(taskRole, "logs:CreateLogStream", "logs:PutLogEvents");
        // No DynamoDB grant: the control plane writes lifecycle state and the reaper reconciles
        // it. A caller-controlled worker must not be able to mutate another run's record.

        // --- Worker image and Fargate task definition -----------------------------------------

        ContainerImage workerImage;
        if (!configuredImage.isBlank()) {
            // A deployment may pre-build and push the image (CI, ECR, ...). Default is to let CDK
            // build docker/worker/Dockerfile from the runner module's build context.
            workerImage = ContainerImage.fromRegistry(configuredImage);
        } else {
            DockerImageAsset workerAsset = DockerImageAsset.Builder.create(this, "WorkerImage")
                    .directory("../scaleout-build-codebuild-runner")
                    .file("docker/worker/Dockerfile")
                    .platform(arm64 ? Platform.LINUX_ARM64 : Platform.LINUX_AMD64)
                    .build();
            workerAsset.getRepository().grantPull(executionRole);
            workerImage = ContainerImage.fromDockerImageAsset(workerAsset);
        }

        FargateTaskDefinition taskDefinition = FargateTaskDefinition.Builder.create(
                        this, "RunnerTaskDefinition")
                .family(RUNNER_NAME)
                .cpu(fargateCpu)
                .memoryLimitMiB(fargateMemoryMiB)
                .ephemeralStorageGiB(fargateEphemeralGiB)
                .executionRole(executionRole)
                .taskRole(taskRole)
                .runtimePlatform(RuntimePlatform.builder()
                        .cpuArchitecture(arm64 ? CpuArchitecture.ARM64 : CpuArchitecture.X86_64)
                        .operatingSystemFamily(OperatingSystemFamily.LINUX)
                        .build())
                .build();

        Map<String, String> containerEnvironment = new HashMap<>();
        containerEnvironment.put(ENV_BUCKET, runnerBucket.getBucketName());
        containerEnvironment.put(ENV_LOG_GROUP_NAME, runnerLogGroup.getLogGroupName());
        containerEnvironment.put("SCALEOUT_RUNNER_LOG_GROUP_NAME",
                runnerLogGroup.getLogGroupName());
        containerEnvironment.put(ENV_ARTIFACT_PREFIX, ARTIFACT_PREFIX);

        taskDefinition.addContainer("runner", ContainerDefinitionOptions.builder()
                .containerName("runner")
                .image(workerImage)
                .essential(true)
                .environment(containerEnvironment)
                .logging(LogDriver.awsLogs(AwsLogDriverProps.builder()
                        .logGroup(runnerLogGroup)
                        .streamPrefix("worker")
                        .build()))
                .build());

        // --- Runner Lambda --------------------------------------------------------------------

        Map<String, String> environment = new HashMap<>();
        environment.put(ENV_BUCKET, runnerBucket.getBucketName());
        environment.put(ENV_TABLE, runsTable.getTableName());
        environment.put(ENV_CLUSTER_ARN, cluster.getClusterArn());
        environment.put(ENV_TASK_DEFINITION_ARN, taskDefinition.getTaskDefinitionArn());
        environment.put(ENV_SUBNET_IDS, String.join(",",
                vpc.selectSubnets(SubnetSelection.builder()
                        .subnetType(SubnetType.PUBLIC).build()).getSubnetIds()));
        environment.put(ENV_SECURITY_GROUP_IDS, taskSecurityGroup.getSecurityGroupId());
        environment.put(ENV_TASK_ROLE_ARN, taskRole.getRoleArn());
        environment.put(ENV_EXECUTION_ROLE_ARN, executionRole.getRoleArn());
        environment.put(ENV_LOG_GROUP_NAME, runnerLogGroup.getLogGroupName());
        environment.put(ENV_CONTAINER_NAME, "runner");
        environment.put(ENV_ASSIGN_PUBLIC_IP, String.valueOf(assignPublicIp));
        environment.put(ENV_HEARTBEAT_TIMEOUT_SECONDS, String.valueOf(heartbeatTimeoutSeconds));
        environment.put(ENV_CLEANUP_GRACE_SECONDS, String.valueOf(cleanupGraceSeconds));
        environment.put(ENV_DEFAULT_TIMEOUT_MINUTES, String.valueOf(defaultTimeoutMinutes));

        // MicroVM is optional. Without an image ARN the runner can only launch Fargate jobs,
        // which is a fully supported deployment, not an error.
        String microvmImageArn = context("microvmImageArn", "");
        String microvmImageVersion = context("microvmImageVersion", "");
        String microvmVpcEgressConnectorArn = context("microvmVpcEgressConnectorArn", "");
        String microvmExecutionRoleArn = context("microvmExecutionRoleArn", "");
        Role microvmExecutionRole = null;
        if (!microvmImageArn.isBlank()) {
            environment.put(ENV_MICROVM_IMAGE_ARN, microvmImageArn);
            environment.put(ENV_MICROVM_IMAGE_VERSION, microvmImageVersion);
            environment.put(ENV_MICROVM_VPC_EGRESS_CONNECTOR_ARN, microvmVpcEgressConnectorArn);

            if (microvmExecutionRoleArn.isBlank()) {
                microvmExecutionRole = createMicrovmExecutionRole(runnerBucket, runnerLogGroup, runsTable);
                microvmExecutionRoleArn = microvmExecutionRole.getRoleArn();
            }
            environment.put(ENV_MICROVM_EXECUTION_ROLE_ARN, microvmExecutionRoleArn);
        }

        Function runnerFunction = Function.Builder.create(this, "RunnerFunction")
                .functionName(RUNNER_NAME)
                .runtime(Runtime.JAVA_25)
                // A shaded jar is bytecode, so ARM_64 is a price/performance choice independent
                // of the worker architecture.
                .architecture(Architecture.ARM_64)
                .handler(handler)
                .code(Code.fromAsset(runnerJar))
                .memorySize(lambdaMemoryMiB)
                .timeout(Duration.seconds(lambdaTimeoutSeconds))
                .logGroup(runnerLogGroup)
                .environment(environment)
                .build();

        // The runner's own logs go to the same group as worker logs. CDK wires the log group
        // permission for a Function.logGroup; add it explicitly as well so the policy is visible
        // in the synthesized template rather than relying on an implicit grant.
        runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("logs:CreateLogStream", "logs:PutLogEvents"))
                .resources(List.of(
                        runnerLogGroup.getLogGroupArn(),
                        runnerLogGroup.getLogGroupArn() + ":*"))
                .build());

        runnerBucket.grantReadWrite(runnerFunction);
        runsTable.grantReadWriteData(runnerFunction);

        /*
         * ECS permissions are resource-unscoped for the same reason the control plane's are:
         * Register/List/Describe operations are registry- or cluster-level. The actual authority
         * boundary is the PassRole statement below, which limits what the function can run.
         */
        runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of(
                        "ecs:RunTask",
                        "ecs:DescribeTasks",
                        "ecs:StopTask",
                        "ecs:ListTasks",
                        "ecs:DescribeTaskDefinition",
                        "ecs:RegisterTaskDefinition",
                        "ecs:ListTaskDefinitions",
                        "ecs:TagResource"))
                .resources(List.of("*"))
                .build());

        runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("iam:PassRole"))
                .resources(List.of(executionRole.getRoleArn(), taskRole.getRoleArn()))
                .conditions(Map.of("StringEquals",
                        Map.of("iam:PassedToService", "ecs-tasks.amazonaws.com")))
                .build());

        if (!microvmImageArn.isBlank()) {
            // MicroVM launch/poll/terminate are scoped to the configured image ARN; the runner
            // cannot run or kill arbitrary MicroVMs in the account.
            // RunMicrovm is scoped to the image. Get/Terminate operate on a MicroVM id, which
            // is not an image ARN, so they cannot be meaningfully resource-scoped.
            runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("lambda:RunMicrovm"))
                    .resources(List.of(microvmImageArn))
                    .build());
            runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of(
                            "lambda:GetMicrovm",
                            "lambda:TerminateMicrovm",
                            "lambda:ListMicrovms"))
                    .resources(List.of("*"))
                    .build());

            // RunMicrovm passes this role to the MicroVM. It is a deployment-owned role; callers
            // never supply it.
            runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("iam:PassRole"))
                    .resources(List.of(microvmExecutionRoleArn))
                    .conditions(Map.of("StringEquals",
                            Map.of("iam:PassedToService", "lambda.amazonaws.com")))
                    .build());

            // The platform defaults RunMicrovm/CreateMicrovmImage to AWS-managed network
            // connectors even when the caller names none; both must be passable. A configured
            // VPC egress connector (for Docker builds that need private network access) is added
            // alongside them.
            List<String> connectors = new ArrayList<>(List.of(
                    String.format("arn:aws:lambda:%s:aws:network-connector:aws-network-connector:INTERNET_EGRESS",
                            this.getRegion()),
                    String.format("arn:aws:lambda:%s:aws:network-connector:aws-network-connector:HTTP_INGRESS",
                            this.getRegion())));
            if (!microvmVpcEgressConnectorArn.isBlank()) {
                connectors.add(microvmVpcEgressConnectorArn);
            }
            runnerFunction.addToRolePolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("lambda:PassNetworkConnector"))
                    .resources(connectors)
                    .build());
        }

        // --- EventBridge reaper ---------------------------------------------------------------
        //
        // Same Lambda, action=reap. The runtime's reaper uses absolute expiry and heartbeat to
        // terminate jobs whose Step Functions execution died. EventBridge invokes the function
        // directly, so CDK adds the resource-policy permission; no public endpoint exists.
        Rule.Builder.create(this, "ReaperSchedule")
                .description("Reaps CodeBuild-compatible runner jobs whose control plane died")
                .schedule(Schedule.rate(Duration.minutes(1)))
                .targets(List.of(LambdaFunction.Builder.create(runnerFunction)
                        .event(RuleTargetInput.fromObject(Map.of("action", "reap")))
                        .build()))
                .build();

        // --- Step Functions -------------------------------------------------------------------

        String runnerArn = runnerFunction.getFunctionArn();
        String definition = renderStateMachine(runnerArn);

        Role stateMachineRole = Role.Builder.create(this, "StateMachineRole")
                .assumedBy(new ServicePrincipal("states.amazonaws.com"))
                .build();
        stateMachineRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("lambda:InvokeFunction"))
                .resources(List.of(runnerArn))
                .build());

        StateMachine stateMachine = StateMachine.Builder.create(this, "RunnerStateMachine")
                .stateMachineName(RUNNER_NAME)
                .stateMachineType(StateMachineType.STANDARD)
                .definitionBody(DefinitionBody.fromString(definition))
                .role(stateMachineRole)
                .build();

        // --- Optional single-command Docker build gateway ---------------------------------------
        //
        // A normal `docker build` needs a long-lived, streaming TCP connection and a build context
        // that can be arbitrarily large. That cannot go through the runner Lambda (6 MB request
        // limit) or the Lambda MicroVM endpoint directly (it requires AWS-issued per-MicroVM
        // headers). The gateway is therefore a separate Fargate data-plane service:
        //
        //   docker CLI -> NLB TLS -> gateway -> dedicated MicroVM dockerd
        //
        // The caller supplies a deployment token and a random session id in DOCKER_HOST's path.
        // The gateway validates the token, lazily starts one MicroVM for that session, and relays
        // bytes without buffering. One session can build/tag/push and then be abandoned; idle and
        // absolute TTLs terminate the MicroVM.
        String dockerBuildCertificateArn = context("dockerBuildCertificateArn", "");
        String dockerBuildHostname = context("dockerBuildHostname", "");
        String dockerGatewayImage = context("dockerGatewayImage", "");
        if (!dockerBuildCertificateArn.isBlank()
                && (microvmImageArn.isBlank() || microvmImageVersion.isBlank())) {
            throw new IllegalArgumentException(
                    "dockerBuildCertificateArn requires microvmImageArn/microvmImageVersion");
        }
        if (!dockerBuildCertificateArn.isBlank() && !microvmImageArn.isBlank()) {
            Secret dockerToken = Secret.Builder.create(this, "DockerGatewayToken")
                    .description("Deployment bearer token for the Scaleout Docker build gateway")
                    .generateSecretString(SecretStringGenerator.builder()
                            .secretStringTemplate("{\"token\":\"\"}")
                            .generateStringKey("token")
                            .excludePunctuation(true)
                            .passwordLength(48)
                            .build())
                    .build();

            Table dockerSessions = Table.Builder.create(this, "DockerSessions")
                    .tableName("scaleout-codebuild-docker-sessions")
                    .partitionKey(Attribute.builder()
                            .name("sessionKey").type(AttributeType.STRING).build())
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .timeToLiveAttribute("ttl")
                    .pointInTimeRecoverySpecification(PointInTimeRecoverySpecification.builder()
                            .pointInTimeRecoveryEnabled(true).build())
                    .removalPolicy(RemovalPolicy.DESTROY)
                    .build();

            Role gatewayTaskRole = Role.Builder.create(this, "DockerGatewayTaskRole")
                    .assumedBy(new ServicePrincipal("ecs-tasks.amazonaws.com"))
                    .description("Runs the Scaleout Docker build gateway and its MicroVMs")
                    .build();
            dockerToken.grantRead(gatewayTaskRole);
            dockerSessions.grantReadWriteData(gatewayTaskRole);
            runnerLogGroup.grantWrite(gatewayTaskRole);
            gatewayTaskRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("lambda:RunMicrovm"))
                    .resources(List.of(microvmImageArn))
                    .build());
            gatewayTaskRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of(
                            "lambda:GetMicrovm",
                            "lambda:TerminateMicrovm",
                            "lambda:CreateMicrovmAuthToken"))
                    .resources(List.of("*"))
                    .build());
            gatewayTaskRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("iam:PassRole"))
                    .resources(List.of(microvmExecutionRoleArn))
                    .conditions(Map.of("StringEquals",
                            Map.of("iam:PassedToService", "lambda.amazonaws.com")))
                    .build());
            List<String> gatewayConnectors = new ArrayList<>(List.of(
                    String.format("arn:aws:lambda:%s:aws:network-connector:aws-network-connector:INTERNET_EGRESS",
                            this.getRegion()),
                    String.format("arn:aws:lambda:%s:aws:network-connector:aws-network-connector:HTTP_INGRESS",
                            this.getRegion())));
            if (!microvmVpcEgressConnectorArn.isBlank()) {
                gatewayConnectors.add(microvmVpcEgressConnectorArn);
            }
            gatewayTaskRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("lambda:PassNetworkConnector"))
                    .resources(gatewayConnectors)
                    .build());

            ContainerImage gatewayImage;
            if (!dockerGatewayImage.isBlank()) {
                gatewayImage = ContainerImage.fromRegistry(dockerGatewayImage);
            } else {
                DockerImageAsset gatewayAsset = DockerImageAsset.Builder.create(
                                this, "DockerGatewayImage")
                        .directory("../scaleout-build-codebuild-runner")
                        .file("docker/gateway/Dockerfile")
                        .platform(arm64 ? Platform.LINUX_ARM64 : Platform.LINUX_AMD64)
                        .build();
                gatewayAsset.getRepository().grantPull(executionRole);
                gatewayImage = ContainerImage.fromDockerImageAsset(gatewayAsset);
            }

            FargateTaskDefinition gatewayTask = FargateTaskDefinition.Builder.create(
                            this, "DockerGatewayTaskDefinition")
                    .family(RUNNER_NAME + "-docker-gateway")
                    .cpu(1024)
                    .memoryLimitMiB(2048)
                    .executionRole(executionRole)
                    .taskRole(gatewayTaskRole)
                    .runtimePlatform(RuntimePlatform.builder()
                            .cpuArchitecture(arm64 ? CpuArchitecture.ARM64 : CpuArchitecture.X86_64)
                            .operatingSystemFamily(OperatingSystemFamily.LINUX)
                            .build())
                    .build();

            Map<String, String> gatewayEnvironment = new HashMap<>();
            gatewayEnvironment.put("SCALEOUT_DOCKER_GATEWAY_TOKEN_SECRET_ARN",
                    dockerToken.getSecretArn());
            gatewayEnvironment.put("SCALEOUT_DOCKER_SESSION_TABLE", dockerSessions.getTableName());
            gatewayEnvironment.put("SCALEOUT_DOCKER_MICROVM_IMAGE_ARN", microvmImageArn);
            gatewayEnvironment.put("SCALEOUT_DOCKER_MICROVM_IMAGE_VERSION", microvmImageVersion);
            gatewayEnvironment.put("SCALEOUT_DOCKER_MICROVM_EXECUTION_ROLE_ARN",
                    microvmExecutionRoleArn);
            gatewayEnvironment.put("SCALEOUT_DOCKER_MICROVM_HTTP_INGRESS_ARN",
                    String.format("arn:aws:lambda:%s:aws:network-connector:aws-network-connector:HTTP_INGRESS",
                            this.getRegion()));
            gatewayEnvironment.put("SCALEOUT_DOCKER_MICROVM_VPC_EGRESS_CONNECTOR_ARN",
                    microvmVpcEgressConnectorArn);
            gatewayEnvironment.put("SCALEOUT_DOCKER_MICROVM_LOG_GROUP",
                    runnerLogGroup.getLogGroupName());

            gatewayTask.addContainer("gateway", ContainerDefinitionOptions.builder()
                    .containerName("docker-gateway")
                    .image(gatewayImage)
                    .essential(true)
                    .environment(gatewayEnvironment)
                    .portMappings(List.of(PortMapping.builder()
                            .containerPort(8080)
                            .protocol(software.amazon.awscdk.services.ecs.Protocol.TCP)
                            .build()))
                    .logging(LogDriver.awsLogs(AwsLogDriverProps.builder()
                            .logGroup(runnerLogGroup)
                            .streamPrefix("docker-gateway")
                            .build()))
                    .build());

            SecurityGroup gatewaySecurityGroup = SecurityGroup.Builder.create(
                            this, "DockerGatewaySecurityGroup")
                    .vpc(vpc)
                    .description("Scaleout Docker gateway: NLB traffic only")
                    .allowAllOutbound(true)
                    .build();

            SecurityGroup nlbSecurityGroup = SecurityGroup.Builder.create(
                            this, "DockerGatewayNlbSecurityGroup")
                    .vpc(vpc)
                    .description("Public TLS ingress for Scaleout Docker builds")
                    .allowAllOutbound(true)
                    .build();
            nlbSecurityGroup.addIngressRule(Peer.anyIpv4(), Port.tcp(443),
                    "Docker clients");

            gatewaySecurityGroup.addIngressRule(
                    Peer.securityGroupId(nlbSecurityGroup.getSecurityGroupId()),
                    Port.tcp(8080), "NLB targets");
            gatewaySecurityGroup.addIngressRule(
                    Peer.ipv4(vpc.getVpcCidrBlock()), Port.tcp(8080),
                    "NLB health checks");

            NetworkLoadBalancer dockerNlb = NetworkLoadBalancer.Builder.create(
                            this, "DockerGatewayNlb")
                    .vpc(vpc)
                    .internetFacing(true)
                    .crossZoneEnabled(true)
                    .securityGroups(List.of(nlbSecurityGroup))
                    .vpcSubnets(SubnetSelection.builder()
                            .subnetType(SubnetType.PUBLIC).build())
                    .build();

            FargateService gatewayService = FargateService.Builder.create(
                            this, "DockerGatewayService")
                    .cluster(cluster)
                    .taskDefinition(gatewayTask)
                    .desiredCount(1)
                    .assignPublicIp(true)
                    .securityGroups(List.of(gatewaySecurityGroup))
                    .vpcSubnets(SubnetSelection.builder()
                            .subnetType(SubnetType.PUBLIC).build())
                    .build();

            NetworkTargetGroup dockerTargetGroup = NetworkTargetGroup.Builder.create(
                            this, "DockerGatewayTargetGroup")
                    .vpc(vpc)
                    .port(8080)
                    .protocol(Protocol.TCP)
                    .targetType(TargetType.IP)
                    .targets(List.of(gatewayService))
                    .proxyProtocolV2(true)
                    .deregistrationDelay(Duration.seconds(30))
                    .healthCheck(HealthCheck.builder()
                            .protocol(Protocol.HTTP)
                            .path("/healthz")
                            .port("8080")
                            .interval(Duration.seconds(30))
                            .timeout(Duration.seconds(5))
                            .healthyThresholdCount(2)
                            .unhealthyThresholdCount(2)
                            .build())
                    .build();

            NetworkListener.Builder.create(this, "DockerGatewayListener")
                    .loadBalancer(dockerNlb)
                    .port(443)
                    .protocol(Protocol.TLS)
                    .certificates(List.of(ListenerCertificate.fromArn(dockerBuildCertificateArn)))
                    .sslPolicy(SslPolicy.RECOMMENDED_TLS)
                    .tcpIdleTimeout(Duration.seconds(6000))
                    .defaultTargetGroups(List.of(dockerTargetGroup))
                    .build();

            String dockerEndpointHost = dockerBuildHostname.isBlank()
                    ? dockerNlb.getLoadBalancerDnsName() : dockerBuildHostname;
            CfnOutput.Builder.create(this, "DockerBuildEndpoint")
                    .value("tcp://" + dockerEndpointHost + ":443")
                    .description("DOCKER_HOST prefix; append /<token>/<session> via docker-env")
                    .build();
            CfnOutput.Builder.create(this, "DockerBuildTokenSecretArn")
                    .value(dockerToken.getSecretArn())
                    .description("Secret passed to scaleout-codebuild docker-env")
                    .build();
        }

        // --- Outputs --------------------------------------------------------------------------

        CfnOutput.Builder.create(this, "RunnerBucketName")
                .value(runnerBucket.getBucketName())
                .description("Runner artifact/source/plan bucket").build();
        CfnOutput.Builder.create(this, "RunnerTableName")
                .value(runsTable.getTableName())
                .description("Run/job state table (runId PK, jobId SK)").build();
        CfnOutput.Builder.create(this, "RunnerStateMachineArn")
                .value(stateMachine.getStateMachineArn())
                .description("Standard state machine started by the run command").build();
        CfnOutput.Builder.create(this, "RunnerClusterArn")
                .value(cluster.getClusterArn())
                .description("ECS cluster for Fargate jobs").build();
        CfnOutput.Builder.create(this, "RunnerLogGroupName")
                .value(runnerLogGroup.getLogGroupName())
                .description("Worker and runner Lambda log group").build();
        CfnOutput.Builder.create(this, "RunnerFunctionArn")
                .value(runnerFunction.getFunctionArn())
                .description("Runner Lambda (StartJob/CheckJob/CancelJob/reap)").build();
        CfnOutput.Builder.create(this, "RunnerTaskDefinitionArn")
                .value(taskDefinition.getTaskDefinitionArn())
                .description("Fargate task definition used for ordinary jobs").build();
        CfnOutput.Builder.create(this, "RunnerTaskRoleArn")
                .value(taskRole.getRoleArn()).build();
        CfnOutput.Builder.create(this, "RunnerExecutionRoleArn")
                .value(executionRole.getRoleArn()).build();
        CfnOutput.Builder.create(this, "RunnerSecurityGroupId")
                .value(taskSecurityGroup.getSecurityGroupId()).build();
        CfnOutput.Builder.create(this, "RunnerVpcId")
                .value(vpc.getVpcId()).build();
        if (microvmExecutionRole != null) {
            CfnOutput.Builder.create(this, "MicrovmExecutionRoleArn")
                    .value(microvmExecutionRole.getRoleArn())
                    .description("Role passed to Lambda MicroVMs at RunMicrovm time").build();
        }
    }

    /**
     * Creates the role a running MicroVM assumes. It has the same data-plane restrictions as the
     * Fargate task role, plus only the ECR repositories explicitly allowed for Docker pushes.
     */
    private Role createMicrovmExecutionRole(Bucket runnerBucket, LogGroup runnerLogGroup,
                                           Table runsTable) {
        Role role = Role.Builder.create(this, "MicrovmExecutionRole")
                .assumedBy(new ServicePrincipal("lambda.amazonaws.com"))
                // IAM role descriptions reject characters outside a limited ASCII/Latin-1 set;
                // an em dash here fails role creation.
                .description("Execution role for CodeBuild-compatible runner MicroVMs")
                .build();
        role.getAssumeRolePolicy().addStatements(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .principals(List.of(new ServicePrincipal("lambda.amazonaws.com")))
                .actions(List.of("sts:TagSession"))
                .build());

        grantRunDataAccess(role, runnerBucket);
        grantSecretReads(role);
        runnerLogGroup.grant(role, "logs:CreateLogStream", "logs:PutLogEvents");
        // No DynamoDB grant: the worker never mutates run records.

        List<String> ecrRepositories = csvContext("microvmEcrRepositoryArns", "");
        if (!ecrRepositories.isEmpty()) {
            // GetAuthorizationToken is account-level by API design and cannot be repository-scoped.
            role.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("ecr:GetAuthorizationToken"))
                    .resources(List.of("*"))
                    .build());
            role.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of(
                            "ecr:BatchCheckLayerAvailability",
                            "ecr:CompleteLayerUpload",
                            "ecr:InitiateLayerUpload",
                            "ecr:PutImage",
                            "ecr:UploadLayerPart",
                            "ecr:BatchGetImage",
                            "ecr:GetDownloadUrlForLayer"))
                    .resources(ecrRepositories)
                    .build());
        }
        return role;
    }

    private void grantRunDataAccess(Role role, Bucket runnerBucket) {
        role.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of(
                        "s3:GetObject",
                        "s3:PutObject",
                        "s3:AbortMultipartUpload"))
                .resources(List.of(runnerBucket.arnForObjects("*")))
                .build());
        // StatusWriter publishes status.json by copying a temporary object and deleting it.
        // Scope deletion to that temporary key only; workers never delete plans, sources,
        // artifacts, or reports.
        role.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("s3:DeleteObject"))
                .resources(List.of(runnerBucket.arnForObjects("*/status/*.tmp-*")))
                .build());
    }

    /**
     * Secret resolution happens in the worker, so the worker roles need read access to the
     * configured references. Defaults permit the deployment to run buildspecs that reference
     * secrets; a security-conscious deployment narrows these context keys to explicit ARNs.
     */
    private void grantSecretReads(Role role) {
        List<String> secretArns = csvContext("workerSecretArns", "");
        if (!secretArns.isEmpty()) {
            role.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"))
                    .resources(secretArns)
                    .build());
        }
        List<String> parameterArns = csvContext("workerSsmParameterArns", "");
        if (!parameterArns.isEmpty()) {
            role.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of(
                            "ssm:GetParameter",
                            "ssm:GetParameters",
                            "ssm:GetParametersByPath"))
                    .resources(parameterArns)
                    .build());
        }
    }

    // ── Renderer ──────────────────────────────────────────────────────────────────────────────

    /**
     * Renders the state machine with the runner module's own {@link StepFunctionsRenderer}. The
     * ASL lives in the runner module, not here; infra only supplies the Lambda ARNs. One runner
     * Lambda serves every lifecycle action, so the same ARN fills all three parameters.
     */
    private static String renderStateMachine(String runnerFunctionArn) {
        StepFunctionsRenderer renderer = new StepFunctionsRendererImpl();
        return renderer.render(runnerFunctionArn, runnerFunctionArn, runnerFunctionArn);
    }

    // ── Context helpers ─────────────────────────────────────────────────────────────────────

    private String context(String key, String defaultValue) {
        Object value = this.getNode().tryGetContext(key);
        return value == null ? defaultValue : String.valueOf(value);
    }

    private int intContext(String key, int defaultValue) {
        String value = context(key, "");
        if (value.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }

    private List<String> csvContext(String key, String defaultValue) {
        String value = context(key, defaultValue);
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(entry -> !entry.isEmpty())
                .collect(Collectors.toList());
    }
}