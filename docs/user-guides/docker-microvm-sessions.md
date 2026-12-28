# Remote Docker builds on Lambda MicroVMs

This optional capability runs an ordinary Docker CLI against a dedicated, short-lived Lambda
MicroVM. It is extracted from the Docker session portion of PR #113; it is independent of the
CodeBuild-compatible runner and the existing scaleout-build control plane.

The Docker client sends API traffic to a random loopback port. `scaleout` tunnels each connection
as a binary WebSocket to the session's authenticated MicroVM ingress, where a small in-guest bridge
writes the bytes to dockerd's Unix socket. The WebSocket preserves Docker's hijacked/upgraded
connections, which the ingress does not forward as raw HTTP upgrades. Lambda only creates the
session, refreshes its ingress token, and terminates it. It never sees the build context or Docker
API stream.

## Security model

- The session Lambda has **no Function URL**. A developer receives access only through
  `lambda:InvokeFunction` on its exact ARN.
- The local proxy binds **only** to `127.0.0.1` and keeps the MicroVM ingress token out of the
  Docker CLI environment.
- Each Docker connection is carried as a binary WebSocket. An in-guest bridge writes the bytes to
  dockerd's Unix socket, preserving Docker's exec/attach hijacks and BuildKit's `/grpc` sessions
  even though the Lambda ingress does not forward arbitrary HTTP `Upgrade` headers.
- Tokens are scoped to port 8080 and expire after one hour. The local proxy refreshes them before
  expiry without restarting Docker.
- Every command gets its own MicroVM. `scaleout docker run -- sh -c 'docker build ... && docker
  push ...'` preserves one daemon and image cache for a build/push pair.
- The session runtime role has CloudWatch Logs access only. It has no S3, DynamoDB, Secrets Manager, ECS,
  ECR, or control-plane permissions. Registry credentials are supplied by the Docker client.
- MicroVM maximum duration defaults to two hours and bounds abandoned client sessions even if a
  process dies before it calls `close`.

## Deploy

The stack has a deliberate two-step bootstrap because the MicroVM image must be built with an S3
artifact bucket and image-build role that the stack creates.

```bash
# Build the session Lambda jar.
mvn -pl scaleout-build-docker-session -am package -DskipTests

# First deploy: creates the artifact bucket and image-build role only.
mvn -pl scaleout-build-docker-infra -am compile
cd scaleout-build-docker-infra
npx aws-cdk@2 deploy ScaleoutBuildDockerMicroVm


# Read the two bootstrap outputs, then create the Docker-capable MicroVM image.
export AWS_REGION=eu-west-1
export MICROVM_ARTIFACT_BUCKET='<DockerMicrovmArtifactsBucketName output>'
export MICROVM_BUILD_ROLE_ARN='<DockerMicrovmImageBuildRoleArn output>'
../scaleout-build-docker-session/docker/microvm/create-microvm-image.sh

# Second deploy: replace the placeholders with script output.
npx aws-cdk@2 deploy ScaleoutBuildDockerMicroVm \
  -c dockerMicrovmImageArn='<image ARN>' \
  -c dockerMicrovmImageVersion='<image version>'
```

The operator who runs `create-microvm-image.sh` needs `lambda:CreateMicrovmImage`,
`lambda:GetMicrovmImageBuild`, `iam:PassRole` on the `DockerMicrovmImageBuildRoleArn` output, and
`lambda:PassNetworkConnector` on the platform's default connector. These are deployment/image-build
permissions, not caller permissions, so they are deliberately absent from the developer policy.

`create-microvm-image.sh` requests `additionalOsCapabilities=["ALL"]`. Docker requires namespaces,
mounts, and overlayfs. This capability belongs only to the isolated session MicroVM, never to a
shared host.

### Optional CDK context

| Context | Default | Purpose |
|---|---:|---|
| `dockerSessionMaximumSeconds` | `7200` | Maximum session/VM duration, 60–7200 seconds |
| `dockerMicrovmVpcEgressConnectorArn` | empty | Private VPC egress connector, if required |
| `dockerSessionJar` | session module target jar | Path to the shaded session Lambda archive |


## Run a Docker command

The only developer IAM permission is the policy in
[`../iam/docker-microvm-session-invoke-policy.json`](../iam/docker-microvm-session-invoke-policy.json),
with its placeholder replaced by the `DockerSessionFunctionArn` stack output.

```bash
export SCALEOUT_DOCKER_SESSION_FUNCTION_ARN='<DockerSessionFunctionArn output>'
export AWS_REGION=eu-west-1

mkdir -p /tmp/scaleout-docker-smoke && cd /tmp/scaleout-docker-smoke
printf 'FROM scratch\nCOPY hello.txt /hello.txt\n' > Dockerfile
printf 'hello from a Lambda MicroVM\n' > hello.txt

# Requires the Docker CLI, but not Docker daemon access on the local machine.
scaleout docker run -- docker build -t scaleout-smoke:local .
scaleout docker run -- docker images scaleout-smoke:local
```

The two commands above intentionally use separate sessions. Keep a build and push in one session:

```bash
scaleout docker run -- sh -c 'docker build -t 123456789012.dkr.ecr.eu-west-1.amazonaws.com/app:1.0 . && docker push 123456789012.dkr.ecr.eu-west-1.amazonaws.com/app:1.0'
```

For Maven, `scaleout-build:docker-build` runs `docker build` directly. Projects that use another

## Local image smoke test

The MicroVM platform uses `overlay2`. Nested Docker on many developer hosts cannot mount overlayfs
inside a test container, so use the image's explicit local-only `vfs` fallback when smoke testing:

```bash
mvn -pl scaleout-build-docker-session -am package -DskipTests
docker build -f scaleout-build-docker-session/docker/microvm/Dockerfile \
  -t scaleout-docker-session scaleout-build-docker-session
docker run --rm --privileged -e SCALEOUT_DOCKER_STORAGE_DRIVER=vfs \
  -p 127.0.0.1:18080:8080 -p 127.0.0.1:19000:9000 scaleout-docker-session
curl http://127.0.0.1:19000/aws/lambda-microvms/runtime/v1/ready
```

Port 8080 now speaks WebSocket, not raw HTTP. Use `DockerLocalProxy` (or a deployed session through
`scaleout docker run`) to send Docker API bytes through it; raw `curl` against 8080 is expected to
fail. `--privileged` and `vfs` are local-test substitutes only. The deployed MicroVM receives its
required capabilities from `additionalOsCapabilities=["ALL"]` and continues to use `overlay2`.
Docker Maven plugin can bind `scaleout-build:docker-proxy` before it and point that plugin at
`${scaleout.docker.host}`, then bind `scaleout-build:docker-proxy-stop` afterwards.
