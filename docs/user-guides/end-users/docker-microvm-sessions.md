# End-user guide: remote Docker builds

Use this guide when PlatformOps has deployed the Docker MicroVM stack and granted your AWS identity
`lambda:InvokeFunction` on its session function. You do not need AWS permissions for Lambda
MicroVMs, ECS, S3, DynamoDB, or ECR to run ordinary builds.

## What you get

- A dedicated Docker daemon in a short-lived Lambda MicroVM for each command.
- No local Docker daemon, no public Docker endpoint, and no inbound access to your machine.
- Docker BuildKit support, including multi-stage builds and `docker-container` builders.
- Optional `docker push` using your own registry credentials.
- CLI and Maven entry points.

What it is not:

- It is not a persistent daemon. Each `scaleout docker run` creates and terminates its own VM.
- It is not a remote file system. Container bind mounts refer to paths inside the MicroVM, not your
  laptop.
- It does not grant your process direct AWS access. Only the session Lambda has MicroVM control
  permissions.

## 1. Prerequisites

Ask PlatformOps for:

- the session function ARN, for example
  `arn:aws:lambda:eu-west-1:123456789012:function:scaleout-build-docker-session`;
- the AWS region;
- confirmation that your IAM identity has `lambda:InvokeFunction` on that exact function;
- if you push images, the ECR repository URI and an identity with `ecr:GetAuthorizationToken` plus
  push permissions on that repository.

Install:

- the Docker CLI (`docker`), with no requirement for a local `dockerd`;
- the AWS CLI v2;
- the `scaleout` CLI (native binary), or use its JVM form.

For the JVM CLI:

```bash
mvn -pl scaleout-build-cli -am package -DskipTests
alias scaleout='java -jar /path/to/scaleout-build/scaleout-build-cli/target/scaleout-build-cli-1.0.1.jar'
```

## 2. Configure your environment

```bash
export AWS_REGION=eu-west-1
export AWS_PROFILE=your-profile                    # if you use named profiles
export SCALEOUT_DOCKER_SESSION_FUNCTION_ARN='<function ARN from PlatformOps>'
```

Optional environment variables:

| Variable | Purpose |
|---|---|
| `AWS_REGION` | Region used for Lambda invocation and registry login |
| `AWS_PROFILE` / standard AWS credential variables | Identity used to invoke the session function |
| `SCALEOUT_DOCKER_SESSION_FUNCTION_ARN` | Session function; can be replaced by `--function-arn` |
| `DOCKER_CONFIG` | Docker CLI config directory; useful to isolate registry credentials |
| `DOCKER_HOST` | Set only inside the child process by `scaleout`; do not export it globally |

Verify access without starting a session:

```bash
aws lambda get-function \
  --function-name "$SCALEOUT_DOCKER_SESSION_FUNCTION_ARN" \
  --region "$AWS_REGION" \
  --query 'Configuration.FunctionName' --output text
```

An `AccessDenied` here means your identity cannot invoke the function; ask PlatformOps to check the
resource ARN and your policy.

## 3. First remote build

Create a small context and build it:

```bash
mkdir -p /tmp/docker-smoke && cd /tmp/docker-smoke
printf 'FROM scratch\nCOPY hello.txt /hello.txt\n' > Dockerfile
printf 'hello from Lambda MicroVM\n' > hello.txt

scaleout docker run -- docker build -t scaleout-smoke:local .
```

What happens:

1. The CLI invokes the session Lambda with `create`.
2. The Lambda starts a dedicated MicroVM from the PlatformOps image.
3. The CLI waits for the MicroVM endpoint and a port-8080 ingress token.
4. A loopback proxy starts on a random local port and sets `DOCKER_HOST` for the child process.
5. Your `docker build` runs against the remote daemon.
6. The session closes and the MicroVM terminates when the command exits.

The command's exit code is preserved. A build failure still triggers session cleanup.

## 4. Session semantics

Each `scaleout docker run` gets a fresh daemon and a fresh image cache:

```bash
scaleout docker run -- docker build -t app:1.0 .
scaleout docker run -- docker images app:1.0   # a different VM; the image is not present
```

To run several commands against one daemon, use one child shell:

```bash
scaleout docker run -- sh -ceu '
  docker build -t app:1.0 .
  docker image inspect app:1.0 >/dev/null
  docker run --rm app:1.0
'
```

Useful options:

```bash
scaleout docker run --wait-seconds 180 -- docker build ...
scaleout docker run --function-arn arn:aws:lambda:... --region eu-west-1 -- docker version
```

`--wait-seconds` bounds the time spent waiting for the daemon to become ready. The default is 120
seconds.

## 5. Build options and registries

All normal `docker build` flags work. Quote the command so the shell does not interpret it locally:

```bash
scaleout docker run -- docker build \
  -f Dockerfile.prod \
  --platform linux/arm64 \
  --build-arg APP_ENV=prod \
  -t 123456789012.dkr.ecr.eu-west-1.amazonaws.com/app:1.0 .
```

The platform is Linux. Building a different CPU architecture requires a builder/emulation setup and
must be validated separately; native `docker build` on the MicroVM produces its own architecture.

### Push to ECR

Export the registry password and target tag so the child shell can use them:

```bash
export AWS_REGION=eu-west-1
export ECR_PASSWORD="$(aws ecr get-login-password --region "$AWS_REGION")"
export IMAGE_TAG="123456789012.dkr.ecr.eu-west-1.amazonaws.com/app:1.0"

scaleout docker run -- sh -ceu '
  printf "%s" "$ECR_PASSWORD" | docker login \
    --username AWS --password-stdin "${IMAGE_TAG%%/*}"
  docker build -t "$IMAGE_TAG" .
  docker push "$IMAGE_TAG"
'
```

The registry credentials are forwarded by Docker's normal registry-auth mechanism. They are not
stored in the session Lambda or MicroVM execution role.

### Isolate Docker credentials

Use a temporary Docker config when your global config contains stale or conflicting credentials:

```bash
mkdir -p /tmp/scaleout-docker-config
printf '{}\n' > /tmp/scaleout-docker-config/config.json
export DOCKER_CONFIG=/tmp/scaleout-docker-config
```

Run `docker login` in the same child shell as `docker push` so the credential is available to that
daemon.

## 6. Maven builds

### Direct `docker build`

```xml
<plugin>
  <groupId>cloud.plasticity</groupId>
  <artifactId>scaleout-build-maven-plugin</artifactId>
  <version>1.0.1</version>
  <executions>
    <execution>
      <goals><goal>docker-build</goal></goals>
    </execution>
  </executions>
  <configuration>
    <functionArn>${env.SCALEOUT_DOCKER_SESSION_FUNCTION_ARN}</functionArn>
    <region>eu-west-1</region>
    <tags><tag>123456789012.dkr.ecr.eu-west-1.amazonaws.com/app:1.0</tag></tags>
  </configuration>
</plugin>
```

Useful properties:

| Property | Purpose |
|---|---|
| `scaleout.docker.sessionFunctionArn` | Session function ARN (or the environment variable) |
| `scaleout.awsRegion` | AWS region (or `AWS_REGION`) |
| `scaleout.docker.waitSeconds` | Daemon readiness timeout, default 120 |
| `docker.command` | Docker executable, default `docker` |
| `docker.context` | Build context, default project basedir |
| `docker.dockerfile` | Dockerfile path |
| `docker.tags` | Tags to apply |
| `docker.platform` | Target platform |

The goal runs in `package` by default.

### Use another Docker Maven plugin

Bind the proxy before the plugin and stop it afterwards:

```xml
<plugin>
  <groupId>cloud.plasticity</groupId>
  <artifactId>scaleout-build-maven-plugin</artifactId>
  <version>1.0.1</version>
  <executions>
    <execution>
      <id>docker-proxy</id>
      <phase>initialize</phase>
      <goals><goal>docker-proxy</goal></goals>
    </execution>
    <execution>
      <id>docker-proxy-stop</id>
      <phase>post-integration-test</phase>
      <goals><goal>docker-proxy-stop</goal></goals>
    </execution>
  </executions>
  <configuration>
    <functionArn>${env.SCALEOUT_DOCKER_SESSION_FUNCTION_ARN}</functionArn>
    <region>eu-west-1</region>
  </configuration>
</plugin>
```

Point the downstream Docker plugin at `${scaleout.docker.host}`. The proxy lives in the Maven JVM,
and a shutdown hook closes the session if the build is interrupted.

## 7. How it works, briefly

- `scaleout` invokes the IAM-protected session Lambda to create a MicroVM.
- The Lambda returns a short-lived endpoint and token, scoped to port 8080.
- The local proxy listens on `127.0.0.1` and opens an authenticated WebSocket per Docker connection.
- A bridge inside the MicroVM writes those bytes to dockerd's Unix socket.
- On exit, `scaleout` calls `close`; the platform also enforces a maximum session duration.

Your build context goes to the MicroVM through that WebSocket. It does not pass through Lambda.

## 8. Troubleshooting

| Symptom | What to check |
|---|---|
| `AccessDenied` invoking the session function | Function ARN, region, `AWS_PROFILE`, and your `lambda:InvokeFunction` policy |
| `Missing --function-arn or SCALEOUT_DOCKER_SESSION_FUNCTION_ARN` | Export the variable or pass `--function-arn` |
| `Docker session did not become ready` | Increase `--wait-seconds`; check with PlatformOps for image/MicroVM startup errors |
| `Cannot connect to the Docker daemon` | You are using a stale `DOCKER_HOST`; only the child of `scaleout docker run` should point at the proxy |
| Public ECR pull returns 403 | Stale `public.ecr.aws` auth in your Docker config; use a clean `DOCKER_CONFIG` or `docker logout public.ecr.aws` |
| ECR push returns unauthorized | Run `docker login` in the same child shell and verify the caller's ECR permissions and repository URI |
| `no upgrade proto` or `unable to upgrade to tcp, received 200` | The MicroVM image is old or its WebSocket bridge is not running; ask PlatformOps to rebuild/redeploy the current image |
| Buildx references an old builder | Remove it with `docker buildx rm <name>` and recreate it inside the current session |
| `docker info` succeeds without `scaleout` | That is your local daemon; it proves nothing about the remote session |
| Local image/container is absent in a later command | Expected: each `scaleout docker run` gets a fresh daemon; chain commands in one `sh -c` |

For failures with a session ID or MicroVM ID, include those IDs, the function ARN, region, timestamp,
and the command output when contacting PlatformOps. Do not share ingress tokens.

## 9. Limits

- The session Lambda is IAM-invoked only; there is no public endpoint.
- The default maximum session is 7200 seconds and can be lowered by PlatformOps.
- Ingress tokens last 60 minutes; the proxy refreshes them for new connections.
- The image cache and filesystem are ephemeral.
- Registry credentials and cloud permissions belong to the caller identity, not the MicroVM.
- Multi-architecture builds, private VPC egress, and custom Docker daemon flags require separate
  platform configuration and qualification.
