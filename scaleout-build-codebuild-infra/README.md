# CodeBuild-compatible runner infrastructure

Independent CDK stack for the runner described in
`docs/design/codebuild-compatible-runner.md`. It shares nothing with the native-build control
plane.

## What it provisions

- S3 bucket `scaleout-codebuild-runner-<account>-<region>`: versioned, TLS-only, public access
  blocked, `RETAIN`.
- DynamoDB table `scaleout-codebuild-runs`: `runId` (PK) / `jobId` (SK), on-demand, TTL on `ttl`,
  point-in-time recovery, `RETAIN`.
- Public-only VPC (no NAT gateway) with an egress-only security group (no inbound rules).
- ECS cluster with Fargate and Fargate Spot capacity providers, and a Fargate task definition
  using `docker/worker/Dockerfile`.
- CloudWatch log group `/scaleout-codebuild/runner` for worker and Lambda logs.
- Runner Lambda (`RunnerJobHandler`) built from the runner module's shaded jar.
- EventBridge rule invoking the same Lambda every minute with `{"action":"reap"}`.
- Standard Step Functions state machine, rendered by the runner module's
  `StepFunctionsRenderer`, with a scoped Lambda-invoke role.
- Fargate task/execution roles, MicroVM execution role (when configured), and scoped
  `iam:PassRole`/network-connector permissions.
- Optional Docker build gateway: a Fargate service behind a TLS NLB, a DynamoDB session table,
  and a Secrets Manager bearer token. Provisioned only when `dockerBuildCertificateArn` and the
  MicroVM image context are supplied.

## Build and synth

Run from this module directory so the relative asset paths resolve:

```bash
# Build the runner jar first; the Lambda asset and the worker image both come from it.
mvn -f ../scaleout-build-codebuild-runner/pom.xml -DskipTests package
mvn -DskipTests package

# Synth/deploy. Use npx cdk, or an installed CDK CLI.
cd scaleout-build-codebuild-infra
npx cdk synth
npx cdk deploy
```

`cdk synth` builds the worker image through CDK's Docker asset support unless `runnerImage` is
supplied. A machine without Docker can still synth with a prebuilt image:

```bash
npx cdk synth -c runnerImage=123456789012.dkr.ecr.eu-west-1.amazonaws.com/runner:latest
```

The optional Docker gateway also builds its image unless `dockerGatewayImage` is supplied:

```bash
npx cdk synth \
  -c runnerImage=123456789012.dkr.ecr.eu-west-1.amazonaws.com/runner:latest \
  -c dockerGatewayImage=123456789012.dkr.ecr.eu-west-1.amazonaws.com/docker-gateway:latest \
  -c microvmImageArn=arn:aws:lambda:eu-west-1:123456789012:microvm-image:runner \
  -c microvmImageVersion=1 \
  -c dockerBuildCertificateArn=arn:aws:acm:eu-west-1:123456789012:certificate/... \
  -c dockerBuildHostname=docker-build.example.com
```

## Context

| Key | Default | Meaning |
|---|---|---|
| `runnerJar` | `../scaleout-build-codebuild-runner/target/scaleout-build-codebuild-runner.jar` | Lambda code asset |
| `runnerImage` | empty (build `docker/worker/Dockerfile`) | Prebuilt worker image URI |
| `runnerHandler` | `ai.codriverlabs.scaleoutbuild.codebuild.runtime.RunnerJobHandler::handleRequest` | Lambda handler |
| `runnerArchitecture` | `x86_64` | Worker task architecture (`x86_64` or `arm64`) |
| `fargateCpu` | `2048` | Task CPU units |
| `fargateMemoryMiB` | `4096` | Task memory |
| `fargateEphemeralGiB` | `50` | Task ephemeral storage |
| `runnerLambdaMemoryMiB` | `1024` | Runner Lambda memory |
| `runnerLambdaTimeoutSeconds` | `300` | Runner Lambda timeout |
| `heartbeatTimeoutSeconds` | `1800` | Heartbeat expiry used by the reaper |
| `cleanupGraceSeconds` | `600` | Added to a plan timeout for backend cleanup |
| `defaultTimeoutMinutes` | `60` | Timeout used when a plan has none |
| `assignPublicIp` | `true` | Required by the public-only VPC |
| `microvmImageArn` | empty | Enables MicroVM support when set |
| `microvmImageVersion` | empty | Image version passed to `RunMicrovm` |
| `microvmExecutionRoleArn` | empty | Use an existing MicroVM execution role; otherwise one is created |
| `microvmVpcEgressConnectorArn` | empty | Optional VPC egress connector for Docker jobs |
| `microvmEcrRepositoryArns` | empty | Comma-separated repositories the MicroVM role may push to |
| `dockerBuildCertificateArn` | empty | ACM certificate for the public Docker gateway; enables the gateway when set with MicroVM image context |
| `dockerBuildHostname` | empty (NLB DNS name) | Public hostname to print in `DockerBuildEndpoint` |
| `dockerGatewayImage` | empty (build `docker/gateway/Dockerfile`) | Prebuilt Docker gateway image URI |
| `workerSecretArns` | empty (secret resolution disabled) | Secrets Manager ARNs the worker roles may read; also list them in runner.json `security.allowedSecretArns` |
| `workerSsmParameterArns` | empty (parameter resolution disabled) | SSM parameter ARNs the worker roles may read; also list them in runner.json `security.allowedSsmParameterArns` |
| `account`, `region` | unset | Optional explicit CDK environment |

The MicroVM image is created separately with
`scaleout-build-codebuild-runner/docker/microvm/create-microvm-image.sh`, which submits it with
`additionalOsCapabilities=["ALL"]`.

## Runtime environment contract

The Lambda receives the `RuntimeConfig` variables used by the runner module:

- `SCALEOUT_RUNNER_BUCKET`, `SCALEOUT_RUNNER_TABLE`, `SCALEOUT_RUNNER_LOG_GROUP`
- `SCALEOUT_RUNNER_CLUSTER_ARN`, `SCALEOUT_RUNNER_TASK_DEFINITION`
- `SCALEOUT_RUNNER_SUBNETS`, `SCALEOUT_RUNNER_SECURITY_GROUPS`
- `SCALEOUT_RUNNER_TASK_ROLE_ARN`, `SCALEOUT_RUNNER_EXECUTION_ROLE_ARN`
- `SCALEOUT_RUNNER_CONTAINER_NAME`, `SCALEOUT_RUNNER_ASSIGN_PUBLIC_IP`
- `SCALEOUT_RUNNER_HEARTBEAT_TIMEOUT_SECONDS`, `SCALEOUT_RUNNER_CLEANUP_GRACE_SECONDS`,
  `SCALEOUT_RUNNER_DEFAULT_TIMEOUT_MINUTES`
- when MicroVM is enabled: `SCALEOUT_RUNNER_MICROVM_IMAGE_ARN`,
  `SCALEOUT_RUNNER_MICROVM_IMAGE_VERSION`, `SCALEOUT_RUNNER_MICROVM_EXECUTION_ROLE_ARN`,
  `SCALEOUT_RUNNER_MICROVM_VPC_EGRESS_CONNECTOR_ARN`

## Outputs

`RunnerBucketName`, `RunnerTableName`, `RunnerStateMachineArn`, `RunnerClusterArn`,
`RunnerLogGroupName`, `RunnerFunctionArn`, `RunnerTaskDefinitionArn`, `RunnerTaskRoleArn`,
`RunnerExecutionRoleArn`, `RunnerSecurityGroupId`, `RunnerVpcId`, and (when created)
`MicrovmExecutionRoleArn`. When the Docker gateway is enabled, the stack also emits
`DockerBuildEndpoint` and `DockerBuildTokenSecretArn`.

## Security notes

- The task security group has no inbound rules.
- `iam:PassRole` for ECS is scoped to the task and execution role ARNs and to
  `ecs-tasks.amazonaws.com`.
- MicroVM launch is scoped to the configured image ARN; `GetMicrovm`/`TerminateMicrovm` and
  `ListMicrovms` require account-level resources because they operate on MicroVM IDs, not image
  ARNs. `iam:PassRole` is scoped to the MicroVM execution role and `lambda.amazonaws.com`.
- `lambda:PassNetworkConnector` is limited to the AWS-managed default connectors and the
  configured VPC egress connector.
- Worker roles cannot start jobs, mutate infrastructure, mutate run records, list the runner
  bucket, or delete stored objects. They can read and write objects under the configured bucket;
  run prefixes are a naming convention, not a tenant boundary. Use a separate deployment for each
  trust level.
- Secret resolution is disabled by default. To enable it, set both the IAM context lists
  (`workerSecretArns`, `workerSsmParameterArns`) and the matching
  `runner.json security.allowedSecretArns` / `allowedSsmParameterArns`. The compiler rejects
  references outside the allowlist before launch.
- The control Lambda has the broader run-record/object permissions it needs to orchestrate and
  reap jobs.
- The optional Docker gateway accepts no direct task ingress: its security group allows port 8080
  only from the NLB security group/VPC health-check path. The NLB is the only public listener and
  uses PROXY protocol v2 so the gateway can recover the real client IP without opening the task
  security group to arbitrary sources.
- The gateway's deployment token is a bearer secret. `docker-env` places it in `DOCKER_HOST`'s
  path because that is the only per-request value the stock Docker CLI preserves. Treat the
  resulting `DOCKER_HOST` as sensitive and avoid logging it.
- Docker BuildKit's `/grpc` and `/session` hijack requests do not carry `DOCKER_HOST`'s path. The
  gateway binds those connections to the most recently authenticated session from the same client
  IP and rejects a second session while one is active. This is suitable for a single-tenant
  deployment, not a shared multi-tenant ingress.