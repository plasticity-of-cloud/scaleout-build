# PlatformOps guide: deploy and operate remote Docker MicroVM sessions

This guide is for the team that owns the AWS account, the Docker MicroVM image, and the IAM grants
for remote Docker users. End users should use the
[end-user guide](../end-users/docker-microvm-sessions.md).

## 1. Responsibilities and boundaries

PlatformOps owns:

- building and versioning the Docker-capable Lambda MicroVM image;
- deploying the standalone `ScaleoutBuildDockerMicroVm` CDK stack;
- granting `lambda:InvokeFunction` on the session function to approved users;
- supplying registry credentials to users when images must be pushed;
- monitoring, capacity, cleanup, upgrades, and incident response.

End users do **not** need control-plane, ECS, S3, DynamoDB, ECR, or Lambda MicroVM permissions. The
session Lambda holds those permissions. A user with only `lambda:InvokeFunction` can create a
MicroVM and use it through the local proxy, but cannot call MicroVM APIs or inspect the session
table directly.

This stack is independent of the scaleout-build native-build control plane. Deploy it only if the
team wants interactive remote Docker daemons.

## 2. Architecture

```text
Docker CLI on a user's host
  │ DOCKER_HOST=tcp://127.0.0.1:<random port>
  ▼
scaleout loopback proxy
  │ one binary WebSocket per Docker connection, TLS to the MicroVM endpoint
  ▼
Lambda MicroVM authenticated ingress (port 8080)
  ▼
DockerWebSocketBridge (in the MicroVM)
  ▼
dockerd Unix socket (/var/run/docker.sock)
```

Control plane (not in the Docker data path):

- `DockerSessionFunction`: IAM-invoked Lambda implementing `create`, `refresh`/`token`, and `close`;
- DynamoDB table `scaleout-build-docker-sessions`: session ID, MicroVM ID, endpoint, expiry, and TTL;
- CloudWatch log group `/scaleout-build/docker-microvm`;
- a minimal MicroVM execution role with CloudWatch Logs only.

The proxy adds the MicroVM ingress token to the WebSocket handshake; the Docker CLI never receives
that token. Lambda never sees build contexts or Docker API bytes.

The WebSocket is intentional. Lambda MicroVM ingress strips arbitrary HTTP/1.1 `Upgrade` headers,
which Docker uses for exec, attach, and BuildKit. A raw HTTP proxy therefore breaks `docker build`
with `no upgrade proto` or `unable to upgrade to tcp, received 200`. The WebSocket carries the same
bytes end to end.

## 3. Prerequisites

### AWS

- A region that supports Lambda MicroVMs.
- An operator role allowed to deploy CloudFormation, Lambda, IAM roles/policies, DynamoDB, S3, and
  CloudWatch Logs.
- For image builds, the operator needs:
  - `lambda:CreateMicrovmImage`;
  - `lambda:GetMicrovmImage`, `lambda:GetMicrovmImageBuild`, and
    `lambda:ListMicrovmImageBuilds`;
  - `iam:PassRole` on `DockerMicrovmImageBuildRoleArn`, conditioned on
    `iam:PassedToService=lambda.amazonaws.com`;
  - `lambda:PassNetworkConnector` on the AWS-managed `INTERNET_EGRESS` connector.
- For the session function itself, the CDK stack grants `lambda:PassNetworkConnector` on both
  AWS-managed connectors, `INTERNET_EGRESS` and `HTTP_INGRESS`. Missing either one causes
  `RunMicrovm` to fail with an authorization error.

### Local build host

- Java 25 and Maven;
- Node 20+ and the CDK CLI (`npx aws-cdk@2` is sufficient);
- AWS CLI v2 with the `lambda-microvms` commands;
- `zip`;
- Docker only if running the local image smoke test.

The image build script uploads the session jar to S3 and calls `CreateMicrovmImage`. It does not
need Docker, because Lambda builds the image from the code-artifact ZIP.

## 4. Build the session Lambda

From the repository root:

```bash
mvn -pl scaleout-build-docker-session -am package -DskipTests
```

The shaded archive is:

```text
scaleout-build-docker-session/target/docker-session.jar
```

## 5. Deploy: bootstrap phase

The stack is intentionally deployed twice. The first deployment creates the S3 artifact bucket and
the image-build role. The Docker MicroVM image cannot be built until those exist.

```bash
cd scaleout-build-docker-infra
npx aws-cdk@2 deploy ScaleoutBuildDockerMicroVm
```

Record the outputs. A convenience shell function:

```bash
stack_output() {
  aws cloudformation describe-stacks \
    --stack-name ScaleoutBuildDockerMicroVm \
    --region "$AWS_REGION" \
    --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" \
    --output text
}
export AWS_REGION=eu-west-1
export MICROVM_ARTIFACT_BUCKET="$(stack_output DockerMicrovmArtifactsBucketName)"
export MICROVM_BUILD_ROLE_ARN="$(stack_output DockerMicrovmImageBuildRoleArn)"
```

The bootstrap template has no session Lambda and no `DockerSessionFunctionArn` output. That is
expected and prevents users from invoking an unconfigured function.

## 6. Build and activate the MicroVM image

Set the image name and region, then run the build script:

```bash
export MICROVM_IMAGE_NAME="scaleout-docker-session"  # use a unique name for parallel environments
./scaleout-build-docker-session/docker/microvm/create-microvm-image.sh
```

The script:

1. packages the Dockerfile, entrypoint, and `docker-session.jar` as a code-artifact ZIP;
2. uploads it to `MICROVM_ARTIFACT_BUCKET`;
3. calls `CreateMicrovmImage` with `additionalOsCapabilities=["ALL"]`;
4. waits for the build to succeed **and** the new version to become active;
5. prints `imageArn imageVersion` on stdout.

`additionalOsCapabilities=["ALL"]` is required for dockerd to create namespaces and mount overlay
filesystems. It is granted to this isolated MicroVM image, not to a shared host.

Optional environment variables:

| Variable | Default | Purpose |
|---|---|---|
| `MICROVM_IMAGE_NAME` | `scaleout-docker-session` | Image name |
| `MICROVM_BASE_IMAGE_ARN` | `arn:aws:lambda:$AWS_REGION:aws:microvm-image:al2023-1` | Managed base image |
| `MICROVM_MINIMUM_MEMORY_MIB` | `4096` | Minimum MicroVM memory |
| `MICROVM_ARTIFACT_PREFIX` | `microvm-images` | S3 key prefix |
| `MICROVM_WAIT` | `true` | Wait for build and active version |

If the build fails, inspect the image-build logs before proceeding. The script exits non-zero and
does not print a usable ARN/version.

## 7. Deploy: enable session resources

Deploy again with both image values:

```bash
cd scaleout-build-docker-infra
npx aws-cdk@2 deploy ScaleoutBuildDockerMicroVm \
  -c dockerMicrovmImageArn="$IMAGE_ARN" \
  -c dockerMicrovmImageVersion="$IMAGE_VERSION"
```

Record `DockerSessionFunctionArn` and `DockerMicrovmExecutionRoleArn`. The stack now contains:

- the session Lambda, with no Function URL;
- the DynamoDB session table;
- the log group;
- the Lambda execution role;
- the MicroVM execution role.

Verify that no public endpoint exists:

```bash
aws lambda get-function-url-config \
  --function-name scaleout-build-docker-session \
  --region "$AWS_REGION"
# Expected: ResourceNotFoundException
```

## 8. Configuration reference

| CDK context | Default | Purpose |
|---|---|---|
| `dockerMicrovmImageArn` | empty | Enables session resources when set with a version |
| `dockerMicrovmImageVersion` | empty | Active image version to run |
| `dockerSessionMaximumSeconds` | `7200` | Maximum session/VM lifetime, 60–7200 seconds |
| `dockerMicrovmVpcEgressConnectorArn` | empty | Optional `VPC_EGRESS` connector for private resources |
| `dockerSessionJar` | `../scaleout-build-docker-session/target/docker-session.jar` | Lambda archive path |
| `account` | pseudo parameter | Explicit account, only when both account and region are supplied |
| `region` | pseudo parameter | Explicit region, only when both account and region are supplied |

To update the image, build a new version and redeploy with the new version. Roll back by redeploying
the previous version.

## 9. Caller IAM

Attach [`docker-microvm-session-invoke-policy.json`](../../iam/docker-microvm-session-invoke-policy.json)
to each approved caller, replacing the placeholder with the exact session function ARN:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "InvokeOnlyDockerSessionFunction",
      "Effect": "Allow",
      "Action": "lambda:InvokeFunction",
      "Resource": "arn:aws:lambda:eu-west-1:123456789012:function:scaleout-build-docker-session"
    }
  ]
}
```

Do not add `lambda:InvokeFunctionUrl`; the function has no Function URL. Do not grant
`lambda:RunMicrovm`, `lambda:CreateMicrovmAuthToken`, DynamoDB, S3, ECS, or Secrets Manager to
callers.

### Registry credentials

The Docker CLI's normal registry authentication is forwarded to the daemon. A caller that needs to
push to ECR therefore needs `ecr:GetAuthorizationToken` plus push rights on the target repository.
That is a separate registry permission, not part of the session policy. The MicroVM execution role
has no ECR permissions.

## 10. Networking

- Ingress: each MicroVM has a dedicated HTTPS endpoint. Tokens are scoped to port 8080 and expire
  after 60 minutes.
- Port 9000 serves the MicroVM lifecycle hooks and is not the user ingress port.
- Egress: by default, the MicroVM can reach the public internet. The stack grants
  `lambda:PassNetworkConnector` on AWS-managed `INTERNET_EGRESS` and `HTTP_INGRESS`.
- For private resources, create a `VPC_EGRESS` network connector and pass
  `dockerMicrovmVpcEgressConnectorArn`. If the VPC also needs internet access, provide NAT or
  service-managed Elastic IPs in the connector configuration. Keep the connector security group free
  of inbound internet rules.

## 11. Operations

### Logs and state

- Session Lambda and MicroVM logs: `/scaleout-build/docker-microvm`.
- Image-build logs: `/aws/lambda-microvms/<image-name>`.
- Session records: `scaleout-build-docker-sessions` (DynamoDB TTL handles abandoned records; the
  MicroVM maximum duration handles compute).

Do not log or persist ingress tokens. Session IDs are bearer capabilities for the session lifetime.

### List and terminate sessions

```bash
aws lambda-microvms list-microvms --region "$AWS_REGION"
aws lambda-microvms get-microvm \
  --microvm-identifier microvm-... --region "$AWS_REGION"
aws lambda-microvms terminate-microvm \
  --microvm-identifier microvm-... --region "$AWS_REGION"
```

Terminate is idempotent and safe for an abandoned session. Prefer a user's `close` path when the
client is still running.

### Cleanup after tests or incidents

1. Terminate test MicroVMs.
2. Delete the test ECR repository and images, if any.
3. Destroy the CDK stack:

   ```bash
   cd scaleout-build-docker-infra
   npx aws-cdk@2 destroy ScaleoutBuildDockerMicroVm --force
   ```

4. The artifact bucket is retained. Empty and delete it when no longer needed:

   ```bash
   aws s3 rm "s3://$MICROVM_ARTIFACT_BUCKET" --recursive
   aws s3api delete-bucket --bucket "$MICROVM_ARTIFACT_BUCKET" --region "$AWS_REGION"
   ```

5. Delete the MicroVM image:

   ```bash
   aws lambda-microvms delete-microvm-image \
     --image-identifier "$IMAGE_ARN" --region "$AWS_REGION"
   ```

## 12. Troubleshooting

| Symptom | Likely cause and action |
|---|---|
| `No active version found for MicroVM image` | The image build is still running or failed. Check `list-microvm-image-builds` and `get-microvm-image`; rerun the build script and wait for activation. |
| `RunMicrovm` denied on `lambda:PassNetworkConnector` | The session role needs both AWS-managed `INTERNET_EGRESS` and `HTTP_INGRESS` connectors. Re-synth/redeploy the current stack. |
| `CreateMicrovmImage` denied | The operator lacks image-build permissions, build-role `iam:PassRole`, or `INTERNET_EGRESS` `PassNetworkConnector`. |
| `no upgrade proto in request` or `unable to upgrade to tcp, received 200` | The MicroVM is running an old image with raw HTTP on port 8080, or the WebSocket bridge is not running. Rebuild the image and check `/scaleout-build/docker-microvm` logs. Raw `curl` to port 8080 is expected to fail. |
| `Docker session did not become ready` | Check Lambda errors and MicroVM logs; verify the endpoint and ingress token, and increase `--wait-seconds` for cold starts. |
| Public ECR pull returns 403 | The caller's Docker config contains stale `public.ecr.aws` auth. Use a clean `DOCKER_CONFIG` or run `docker logout public.ecr.aws`. |
| ECR push denied | The caller identity needs `ecr:GetAuthorizationToken` and repository push rights. The MicroVM role does not supply these. |
| `docker info` works locally | The user is testing the host daemon. `scaleout docker run` sets `DOCKER_HOST` only for its child process. |
| Buildx cannot find an old builder | Delete/recreate builders that point at an old loopback proxy port; `docker buildx rm <name>`. |
| Docker daemon exits in a local container test | Nested Docker cannot mount overlayfs. Use `SCALEOUT_DOCKER_STORAGE_DRIVER=vfs` only for local tests; deployed MicroVMs use `overlay2`. |

## 13. Qualification and release checklist

Before enabling users:

- [ ] `mvn -B clean verify` passes.
- [ ] `scripts/verify-synth.sh` passes in both control-plane modes.
- [ ] `scripts/verify-docker-microvm-synth.sh` passes.
- [ ] A deployed-AWS run of `.github/workflows/docker-microvm-e2e.yml` passes.
- [ ] The caller policy grants only `lambda:InvokeFunction`.
- [ ] The execution role has no S3/DynamoDB/Secrets Manager/ECS/ECR permissions.
- [ ] The session Lambda has no Function URL.
- [ ] Cleanup and image deletion have been verified.

The E2E script covers DMS-E2E-01 through DMS-E2E-07, DMS-E2E-09, and DMS-E2E-11. Token refresh
(DMS-E2E-08), private VPC egress (DMS-E2E-10), and third-party Maven plugin integration
(DMS-E2E-12) need environment-specific qualification. See
[the full coverage plan](../../design/microvm/docker-support/e2e-test-coverage/README.md).

## Kiro Cloud private networking

For Kiro Web/Kiro Cloud sessions that must reach the Docker session Lambda and MicroVM ingress
through a customer VPC, see [Kiro Cloud VPC connectivity](kiro-cloud-vpc-connectivity.md). It
covers Kiro VPC connections, Lambda and Lambda MicroVM interface endpoints, endpoint policies,
VPC egress connectors, and direct VPC peering routes.

## 14. Cost and capacity notes

- MicroVM compute is billed for its configured memory/vCPU while running, including idle time until
  close or maximum duration.
- The default maximum session is two hours. A caller that exits normally closes the VM; an
  abandoned VM terminates at that limit.
- Additional costs include Lambda invocation, CloudWatch Logs, DynamoDB on-demand requests, S3
  artifact storage, ECR storage/data transfer, and any VPC NAT/Elastic IP configuration.
- Set `dockerSessionMaximumSeconds` to the shortest value that covers expected workflows, and delete
  unused image versions and artifact buckets.
