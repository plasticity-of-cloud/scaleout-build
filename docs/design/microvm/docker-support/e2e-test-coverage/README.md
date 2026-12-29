# Docker MicroVM end-to-end test coverage

This directory defines the AWS end-to-end coverage required for the optional remote Docker capability
introduced in [PR #138](https://github.com/plasticity-of-cloud/scaleout-build/pull/138).

The feature lets a local Docker CLI use a dedicated Lambda MicroVM daemon without a local Docker
daemon or public Docker endpoint:

```text
Docker CLI
  │ DOCKER_HOST=tcp://127.0.0.1:<random port>
  ▼
scaleout loopback proxy
  │ binary WebSocket over HTTPS + X-aws-proxy-auth token
  ▼
Lambda MicroVM authenticated ingress
  ▼
in-guest WebSocket bridge -> dockerd Unix socket in one dedicated MicroVM
```

The caller invokes the `DockerSessionFunction` only to create, refresh, and close a session.
Docker API data, BuildKit sessions, and build context bytes bypass Lambda and travel directly between
the local proxy and the MicroVM ingress.

Unit tests, CDK synth checks, and the local privileged-container smoke test cover code shape and
basic protocol behavior. They cannot establish that Lambda MicroVM image capabilities, authenticated
ingress, AWS-issued tokens, IAM conditions, and BuildKit's real upgraded connections work together.
This document defines that missing deployed-AWS test suite.

## Scope and non-goals

This suite covers the extracted Docker-session capability only:

- `scaleout-build-docker-session`
- `scaleout-build-docker-infra`
- `scaleout docker run`
- Maven `docker-build`, `docker-proxy`, and `docker-proxy-stop` goals

It does **not** cover the existing native-image build control plane, Fargate agent, CodeBuild
compatibility runner proposed in PR #113, or a generic public Docker hosting service.

The tests must run in a dedicated AWS account or an isolated test prefix. They create MicroVMs and
may push to an ECR repository, so they are manual or explicitly opted-in integration tests, never a
pull-request default.

## Acceptance criteria

The feature is ready for an initial production deployment when all required cases below pass in one
AWS region with the exact image and stack artifacts intended for deployment:

1. A caller with only `lambda:InvokeFunction` on the session function can build and push an image.
2. The Docker daemon, build context, and BuildKit traffic never transit the session Lambda.
3. The caller cannot obtain direct MicroVM, DynamoDB, S3, ECS, or secrets access from the session
   policy.
4. The MicroVM execution role has only log access; ECR permissions come from the registry
   credentials supplied by the Docker client.
5. Tokens work only for port 8080, refresh transparently, and are never exposed through
   `DOCKER_HOST`, process arguments, or normal client output.
6. Registry credentials are supplied through normal Docker client authentication; the session
   capability never broadens caller IAM to a registry automatically.
7. Explicit close, failed builds, terminal MicroVM states, and abandoned clients leave no live
   MicroVM beyond the configured maximum session duration.
8. The session path supports Docker BuildKit's normal `docker build` behavior, including its
   upgraded/hijacked connections.

## Environment and fixtures

### AWS resources

Deploy `ScaleoutBuildDockerMicroVm` as documented in
[`docs/user-guides/docker-microvm-sessions.md`](../../../../user-guides/docker-microvm-sessions.md).
The deployment is intentionally two-step:

1. Deploy without `dockerMicrovmImageArn`/`dockerMicrovmImageVersion`. Record:
   - `DockerMicrovmArtifactsBucketName`
   - `DockerMicrovmImageBuildRoleArn`
2. Build the Docker MicroVM image with
   `scaleout-build-docker-session/docker/microvm/create-microvm-image.sh`.
3. Redeploy with the returned image ARN and image version. Record:
   - `DockerSessionFunctionArn`
   - `DockerMicrovmExecutionRoleArn`

For ECR push tests, create a dedicated repository, for example
`scaleout-docker-e2e-<run-id>`. The Docker push uses the ECR identity supplied through normal Docker
registry authentication on the caller; the MicroVM execution role receives no ECR permissions.

### Test identities

Create distinct identities or permission sets. Record their ARNs in the test evidence.

| Identity | Required permission | Must not receive |
|---|---|---|
| `docker-session-caller` | `lambda:InvokeFunction` on the exact `DockerSessionFunctionArn` | Lambda MicroVM, DynamoDB, S3, ECS, Secrets Manager, IAM, or broad ECR permissions |
| deployment/image operator | CDK deployment plus image-build permissions | Not used for caller-boundary tests |
| ECR-push test caller | Session invocation plus ECR login/push rights to the dedicated test repository | Any production or unlisted ECR repository |
| Docker MicroVM execution role | Supplied by the stack | S3, DynamoDB, ECS, Secrets Manager, ECR, and control-plane access |

Start from [`docs/iam/docker-microvm-session-invoke-policy.json`](../../../../iam/docker-microvm-session-invoke-policy.json)
for the caller policy. Replace the placeholder with the exact session function ARN.

### Client host requirements

The test host needs:

- AWS credentials for `docker-session-caller`;
- outbound HTTPS to the Lambda API in the deployment region;
- outbound HTTPS to the MicroVM ingress endpoint;
- the built `scaleout` CLI and Docker CLI;
- **no Docker daemon** requirement or Docker socket mount.

Before every test, confirm no daemon is being used accidentally:

```bash
unset DOCKER_HOST DOCKER_TLS_VERIFY DOCKER_CERT_PATH
! docker info >/dev/null 2>&1 || {
  echo 'Local Docker daemon is reachable; stop it or run tests in an isolated host.' >&2
  exit 1
}
```

The final command may legitimately fail because no local daemon exists. `scaleout docker run` starts
its own loopback proxy and sets `DOCKER_HOST` only in its child process.

### Standard test fixture

```bash
export AWS_REGION=eu-west-1
export SCALEOUT_DOCKER_SESSION_FUNCTION_ARN='<DockerSessionFunctionArn output>'
export ECR_REPOSITORY="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/scaleout-docker-e2e-${RUN_ID}"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"
printf 'FROM public.ecr.aws/docker/library/alpine:3.21\nCOPY hello.txt /hello.txt\n' > Dockerfile
printf 'scaleout Docker MicroVM E2E\n' > hello.txt
```

Use a unique `RUN_ID` per execution. Record the image digest, session function ARN, image ARN/version,
stack name, region, timestamps, and CloudWatch log stream names in the evidence record.

## Required deployed-AWS cases

### DMS-E2E-01: bootstrap and final deployment

**Purpose:** prove the two-step image/bootstrap model is deployable and does not accidentally expose a
session function before a Docker-capable image exists.

1. Deploy the stack without image context.
2. Assert outputs contain the artifact bucket and image-build role but no `DockerSessionFunctionArn`.
3. Build and wait for the MicroVM image to reach its successful terminal state.
4. Redeploy with image ARN/version.
5. Assert `DockerSessionFunctionArn` and `DockerMicrovmExecutionRoleArn` now exist.
6. Inspect CloudFormation: exactly one Lambda session function, one session table, and no Lambda
   Function URL resource.

**Pass:** both phases deploy cleanly; the final template contains no public Docker endpoint.

### DMS-E2E-02: session lifecycle and record cleanup

**Purpose:** prove the Lambda handler creates a MicroVM, records it, mints a usable ingress token,
and explicitly cleans it up.

1. Invoke `{"action":"create"}` using `docker-session-caller`.
2. Record `sessionId`, `microvmId`, endpoint, expiry, and the DynamoDB item.
3. Poll `{"action":"refresh","sessionId":"..."}` until it returns a non-empty token and an
   endpoint.
4. Complete a WebSocket handshake to that endpoint with the token in `X-aws-proxy-auth`, then close
   it. Raw HTTP `_ping` is not a readiness check: the in-guest bridge intentionally accepts only
   WebSocket traffic.
5. Invoke `{"action":"close","sessionId":"..."}`.
5. Poll `GetMicrovm` as the deployment operator until the MicroVM is terminal.
6. Assert the DynamoDB item no longer exists.
7. Invoke `close` again.

**Pass:** close is idempotent and returns `TERMINATED` or `NOT_FOUND`; no session record remains.

### DMS-E2E-03: Docker CLI without a local daemon

**Purpose:** prove the public CLI path uses only the loopback proxy and the remote daemon.

```bash
scaleout docker run -- docker version
scaleout docker run -- docker build -t scaleout-smoke:local .
scaleout docker run -- docker images scaleout-smoke:local
```

The first two commands intentionally create different sessions. The third is expected to show no
image because it uses yet another daemon. Then prove session persistence within one command:

```bash
scaleout docker run -- sh -ceu '
  docker build -t scaleout-smoke:local .
  docker image inspect scaleout-smoke:local >/dev/null
'
```

**Pass:** all commands work while local `docker info` fails. The final shell sees the image it built.

### DMS-E2E-04: BuildKit and build-context transport

**Purpose:** exercise the protocol paths ordinary HTTP proxy tests cannot cover.

Build a multi-layer fixture with a `.dockerignore`, a build argument, and BuildKit enabled:

```bash
cat > Dockerfile <<'EOF'
# syntax=docker/dockerfile:1
FROM public.ecr.aws/docker/library/alpine:3.21 AS build
ARG MESSAGE
RUN printf '%s\n' "$MESSAGE" >/message.txt
FROM scratch
COPY --from=build /message.txt /message.txt
COPY hello.txt /hello.txt
EOF
printf 'ignored\n' > ignored.txt
printf 'ignored.txt\n' > .dockerignore

scaleout docker run -- sh -ceu '
  export DOCKER_BUILDKIT=1
  docker build --progress=plain --build-arg MESSAGE=buildkit-through-ingress \
    -t scaleout-buildkit:local .
  docker image inspect scaleout-buildkit:local >/dev/null
'
```

**Pass:** the build succeeds. Preserve client output: it is evidence that BuildKit's `/session` and
upgraded/hijacked traffic traversed the proxy.

### DMS-E2E-05: ECR push with caller-supplied registry authentication

**Purpose:** prove Docker's ordinary registry authentication works through the proxy without giving
the normal session caller any ECR permissions.

Obtain the ECR password on the **caller** host. The remote image deliberately does not carry the
AWS CLI or copy caller credentials. Docker forwards the normal registry-auth configuration with the
build/push request.

```bash
export ECR_PASSWORD="$(aws ecr get-login-password --region "$AWS_REGION")"
export IMAGE_TAG="${ECR_REPOSITORY}:$(date +%s)"
scaleout docker run -- sh -ceu '
  printf "%s" "$ECR_PASSWORD" | docker login --username AWS --password-stdin "${ECR_REPOSITORY%%/*}"
  docker build -t "$IMAGE_TAG" .
  docker push "$IMAGE_TAG"
'
```

This case uses the separate `ECR-push test caller` identity or a temporary policy grant. The ordinary
`docker-session-caller` must remain limited to session Lambda invocation. Then:

1. Confirm the image digest in the dedicated repository.
2. Repeat with a token/identity lacking repository write permissions, or against an unlisted
   repository.

**Pass:** the allowlisted push succeeds; the unlisted push is denied. Record CloudTrail/ECR error
text for the denied case.

### DMS-E2E-06: caller IAM isolation

**Purpose:** prove the caller needs no infrastructure permissions beyond session Lambda invocation.

As `docker-session-caller`, attempt the following after a successful Docker build:

```bash
aws lambda get-function --function-name "$SCALEOUT_DOCKER_SESSION_FUNCTION_ARN"
aws dynamodb scan --table-name scaleout-build-docker-sessions
aws lambda-microvms list-microvms
aws s3 ls
aws secretsmanager list-secrets
```

The exact table name may differ from the example. Use the deployed resource name.

**Pass:** `scaleout docker run` succeeds, while all direct infrastructure calls are denied. The
caller must also be unable to invoke an unrelated Lambda function.

### DMS-E2E-07: runtime-role isolation

**Purpose:** verify the role inside the Docker MicroVM is least-privilege.

Run these through one Docker session. The image does not include the AWS CLI by design, so use a
small test image that does, or temporarily include a controlled diagnostic command in a test image.

- `sts get-caller-identity` succeeds and identifies `DockerMicrovmExecutionRole`.
- S3 list/get, DynamoDB scan, Secrets Manager list, ECS list, and invoking the session Lambda fail.
- ECR authorization is not assumed: normal Docker registry credentials are supplied by the caller
  in DMS-E2E-05. If a future image adds an ECR credential helper, test its repository allowlist here.
- CloudWatch log writes occur through the platform/runtime path, but the role cannot enumerate
  unrelated log groups.

**Pass:** each capability matches the CDK policy exactly. Do not weaken the production role merely
to make diagnostics easier.

### DMS-E2E-08: token refresh

**Purpose:** prove a long-running client does not need a new Docker session after the initial
60-minute ingress token expires.

For practical test duration, make the refresh lead time configurable in a test-only client build or
run a session for more than 55 minutes. Do not shorten AWS token lifetime in production code.

1. Start one CLI/proxy process and run an initial Docker command.
2. Wait through the proxy refresh threshold.
3. Run another Docker command through the same proxy process.
4. Record two refresh Lambda invocations and verify the MicroVM ID did not change.

**Pass:** the second command succeeds with a renewed token and the same MicroVM ID.

### DMS-E2E-09: terminal states and failure handling

**Purpose:** ensure errors do not create false readiness or leaked resources.

| Scenario | Expected result |
|---|---|
| Invalid image ARN/version at deployment or invocation | Clear configuration/AWS error; no session record is retained |
| MicroVM is manually terminated before refresh | Refresh fails with a terminal-state error and returns no token |
| Session Lambda invocation is denied | CLI reports the invocation error and starts no proxy child process |
| Build command exits non-zero | CLI preserves the child exit code and calls `close` in `finally` |
| `close` races with platform termination | Close remains idempotent; DynamoDB record is removed |
| Client process is killed | VM remains only until `dockerSessionMaximumSeconds`, then platform terminates it |

For the abandoned-client case, run the session with a short test deployment value such as 120 seconds,
kill the CLI process after `create`, and poll the MicroVM until terminal. Restore the production
maximum after the test.

### DMS-E2E-10: private VPC egress, when configured

**Purpose:** validate the optional private-network path without broadening public access.

Deploy with `dockerMicrovmVpcEgressConnectorArn`, then build an image that pulls from or pushes to a
private registry/service reachable only through that connector.

**Pass:** the configured private path works. A comparison deployment without the connector cannot
reach that private target. The session Lambda still has no Function URL and Docker ingress remains
authenticated on port 8080 only.

## Maven integration cases

Run these after the CLI path passes. They confirm Maven lifecycle behavior, not MicroVM platform
behavior.

### DMS-E2E-11: `docker-build` goal

Bind `scaleout-build:docker-build` to a test project and run `mvn package` with
`scaleout.docker.sessionFunctionArn` and `scaleout.awsRegion` configured.

**Pass:** the goal builds remotely, returns the Docker process failure code as a Maven failure when
applicable, and closes the session on both success and failure.

### DMS-E2E-12: proxy goals for another Docker Maven plugin

Bind `docker-proxy` at `initialize`, configure the downstream Docker plugin's host as
`${scaleout.docker.host}`, and bind `docker-proxy-stop` at `post-integration-test`.

**Pass:** the downstream plugin uses the remote daemon; the stop goal removes the session. Interrupt
the Maven process once to verify the shutdown hook also closes it.

## Evidence and cleanup

For every run, retain:

- Git commit, artifact versions, MicroVM image ARN/version, stack outputs, region, and account;
- caller identity ARN and the exact caller policy used;
- session IDs and MicroVM IDs, stored in restricted test logs only;
- CLI/Maven output with ingress tokens redacted;
- CloudWatch session log stream names and relevant CloudTrail events;
- ECR image digests and explicit denied-action output for isolation cases;
- MicroVM termination timestamps and DynamoDB record deletion evidence.

After the run:

1. Delete test ECR images and repository if it was created solely for the run.
2. Confirm no active MicroVM remains for every recorded ID.
3. Confirm the session table has no records for the test run.
4. Destroy the standalone test stack unless it is retained as a controlled integration environment.
5. Delete the retained artifact bucket contents before deleting the bucket, if the stack policy kept it.

## Automation implementation

The suite is implemented in `scripts/e2e/docker-microvm-e2e.sh` and the manually dispatched
`.github/workflows/docker-microvm-e2e.yml` workflow. The script builds all artifacts, performs the
two-phase deployment, creates and waits for the MicroVM image, runs the functional/security cases,
and cleans up the stack, ECR repository, image, and temporary IAM identities.

Automated coverage currently includes DMS-E2E-01 through DMS-E2E-07, DMS-E2E-09, and DMS-E2E-11.
The workflow exposes inputs for region, session maximum duration, retaining the stack, IAM isolation,
and abandonment coverage. `REUSE_IMAGE_ARN`/`REUSE_IMAGE_VERSION` allow faster iteration against an
already-built image, and `KEEP_IMAGE=true` preserves it for a subsequent run.

DMS-E2E-08 (waiting more than 55 minutes for token refresh), DMS-E2E-10 (private VPC egress, which
requires customer-specific connector fixtures), and DMS-E2E-12 (`docker-proxy` with a third-party
Docker Maven plugin) remain manual qualification cases. DMS-E2E-11 (`docker-build`) is automated.

The first successful full run happened on 2026-12-28 in `eu-west-1`; it exercised:

- bootstrap and final CDK deployments;
- create/refresh/close and ingress token retrieval;
- Docker CLI builds and BuildKit through the WebSocket proxy;
- ECR push with caller-supplied registry authentication;
- an invoke-only caller identity and execution-role policy assertions;
- abandonment termination at a 120-second maximum duration;
- the Maven `docker-build` goal;
- cleanup of all test resources.

## Why the data plane is WebSocket

The first deployed runs exposed an important platform behavior: Lambda MicroVM ingress strips
arbitrary HTTP/1.1 `Upgrade` headers. Raw forwarding of Docker's `Upgrade: tcp` or `h2c` requests
made the daemon return normal HTTP responses (or `no upgrade proto`), breaking BuildKit.

The implementation therefore uses a binary WebSocket for each Docker client connection:

1. `DockerLocalProxy` accepts a loopback TCP connection and opens one authenticated WebSocket to
   the MicroVM ingress.
2. Lambda ingress carries WebSocket frames to port 8080 in the MicroVM.
3. `DockerWebSocketBridge` writes those bytes to dockerd's Unix socket and returns the responses.
4. Docker's hijacked streams remain byte-for-byte intact, so BuildKit's gRPC and exec sessions work.

A regression test covers the old duplicate-`Upgrade` failure, and the deployed suite now verifies
both the standard `docker` builder and a `docker-container` BuildKit builder.

## Automation plan

Keep PR CI at the current deterministic level:

- unit tests for handler lifecycle and proxy header injection;
- `scripts/verify-docker-microvm-synth.sh` for the CDK template;
- ordinary reactor and native-function checks.

Add deployed cases to a manually dispatched workflow or protected integration account after the first
manual qualification. The workflow should:

1. generate a unique run ID and isolated ECR repository;
2. deploy/bootstrap/build image/redeploy;
3. run DMS-E2E-02 through DMS-E2E-06;
4. always close sessions, terminate recorded MicroVMs, and remove test artifacts in a final cleanup
   step;
5. upload redacted evidence and CloudWatch links as workflow artifacts.

Do not make the tests automatic on every pull request. They create billable MicroVMs, require
privileged deployment credentials, and carry a larger cleanup blast radius than the repository's
normal CI checks.
