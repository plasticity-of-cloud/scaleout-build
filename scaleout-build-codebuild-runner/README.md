# CodeBuild-compatible runner

This module is a **separate execution model** from the native-image build control plane. It compiles
a validated subset of a CodeBuild project and buildspec into an execution plan, then runs that plan
on ECS Fargate or Lambda MicroVM.

It is not a drop-in replacement for every CodeBuild feature. Unsupported constructs are rejected
before any AWS resource is launched. See [`docs/design/codebuild-compatible-runner.md`](../docs/design/codebuild-compatible-runner.md)
for the full contract.

## CLI

Build the shaded CLI:

```bash
mvn -f scaleout-build-codebuild-runner/pom.xml -DskipTests package
java -jar scaleout-build-codebuild-runner/target/scaleout-build-codebuild-runner.jar --help
```

Validate a project and buildspec offline:

```bash
java -jar scaleout-build-codebuild-runner/target/scaleout-build-codebuild-runner.jar \
  validate \
  --project project.json \
  --buildspec buildspec.yml \
  --runner-config runner.json
```

Compile a deterministic plan, or run it:

```bash
java -jar scaleout-build-codebuild-runner/target/scaleout-build-codebuild-runner.jar \
  plan --project project.json --buildspec buildspec.yml --runner-config runner.json

java -jar scaleout-build-codebuild-runner/target/scaleout-build-codebuild-runner.jar \
  run --project project.json --buildspec buildspec.yml --runner-config runner.json \
  --source ./src --state-machine-arn arn:aws:states:... --wait
```

Exit codes: `0` success, `1` execution/internal failure, `2` validation or usage failure.

## Supported subset

- Buildspec `version: 0.2`.
- `env.variables`, `env.parameter-store`, and `env.secrets-manager`.
- `install`, `pre_build`, `build`, and `post_build` phases with `commands`, `finally`,
  `on-failure: ABORT|CONTINUE`, and CodeBuild's implicit post-build transition.
- S3 artifacts (primary and secondary) with `base-directory`, `discard-paths`, and
  `exclude-paths`.
- JUnit XML reports.
- One job per run. Fargate for ordinary projects; Lambda MicroVM for
  `environment.privilegedMode=true` projects that need a Docker daemon.

Unsupported fields—including `batch`, `runtime-versions`, `proxy`, `cache`, `run-as`, `shell`,
`exported-variables`, `retry`, and unknown keys—are rejected before execution.

## Worker modes

The shaded jar contains two worker entry points:

```bash
# Fargate: run a plan and exit with its terminal status
java -cp scaleout-build-codebuild-runner.jar \
  ai.codriverlabs.scaleoutbuild.codebuild.worker.WorkerMain \
  --plan-uri s3://bucket/prefix/run-id/plan.json

# Lambda MicroVM: lifecycle hook server used by the Docker-builder image
java -cp scaleout-build-codebuild-runner.jar \
  ai.codriverlabs.scaleoutbuild.codebuild.worker.WorkerMain \
  --hook-server --port 9000
```

The worker resolves secrets inside the execution boundary, writes status to
`<prefix>/<runId>/status/<jobId>.json`, and uploads artifacts/reports beneath the same run prefix.

## Container images

- `docker/worker/Dockerfile` — Fargate worker. No Docker daemon; ordinary jobs only.
- `docker/microvm/` — Docker-builder MicroVM image. See its README for the image-build role and
  `additionalOsCapabilities=["ALL"]` requirement.
- `docker/gateway/Dockerfile` — streaming Docker Engine API gateway used by the optional
  single-command Docker build endpoint.

The MicroVM image is built separately and supplied to the CDK stack through `microvmImageArn` and
`microvmImageVersion`. This is a deployment-time choice; buildspec callers cannot select an image.

## Single-command remote Docker build

The optional Docker gateway lets a normal Docker CLI build run on a dedicated, short-lived
Lambda MicroVM instead of the developer's machine:

```bash
eval "$(java -jar scaleout-build-codebuild-runner.jar docker-env \
  --gateway docker-build.example.com \
  --token-secret-arn arn:aws:secretsmanager:eu-west-1:123456789012:secret:...)"

docker build -t registry.example.com/app:1.0 .
docker push registry.example.com/app:1.0   # same session, same MicroVM
```

`docker-env` prints a `DOCKER_HOST` of the form
`tcp://docker-build.example.com:443/<deployment-token>/<session-id>`. Docker preserves the path
prefix on normal API requests, so no wrapper and no custom Docker client configuration is needed.
The gateway starts one MicroVM for that session on the first request, keeps it warm for subsequent
build/tag/push calls, and terminates it after the idle timeout (15 minutes by default, 2 hours
absolute maximum).

For Kiro Web/Cloud or other CI sessions, set `SCALEOUT_DOCKER_TOKEN` from the deployment secret and
omit `--token-secret-arn`; that path needs no AWS IAM permissions. If the session reads the secret
itself, one `secretsmanager:GetSecretValue` grant on the exact secret is sufficient. See
[`docs/iam/kiro-docker-build-test.md`](../docs/iam/kiro-docker-build-test.md) and its
[least-privilege policy template](../docs/iam/kiro-docker-build-test-policy.json).

### Why a gateway exists

A Docker build context is a large, streaming HTTP request, and BuildKit uses upgraded `/grpc` and
`/session` connections. Neither fits the runner Lambda's request limits. The gateway is a Fargate
service behind a TLS Network Load Balancer:

```
docker CLI ──TLS──> NLB ──> Docker build gateway ──HTTPS + MicroVM token──> dockerd in MicroVM
```

It streams bytes and never buffers the build context. The MicroVM is the isolation boundary, so
each session gets its own Docker daemon, image cache, and credentials.

### Deployment

The gateway reads its deployment token at startup. Rotate the secret and restart the gateway ECS
service to invalidate old tokens. Because the token is embedded in `DOCKER_HOST`, treat that value
as sensitive and avoid printing it in CI logs or error reports.

The gateway is opt-in. It is synthesized only when both of these are set:

- `microvmImageArn` and `microvmImageVersion`, pointing at the Docker-builder MicroVM image;
- `dockerBuildCertificateArn`, an ACM certificate for the gateway's public hostname.

An optional `dockerBuildHostname` sets the hostname printed in the `DockerBuildEndpoint` output;
otherwise the NLB DNS name is used. Point a DNS CNAME at the NLB and use a certificate covering the
chosen hostname. The stack also outputs `DockerBuildTokenSecretArn`, which is passed to
`docker-env`.

The gateway listens for BuildKit as well as classic builds. Docker's `/grpc` and `/session` hijack
requests do not include `DOCKER_HOST`'s path, so the gateway binds them to the most recently
authenticated session from the same client IP. The NLB target group uses PROXY protocol v2 so the
gateway sees the real client IP without exposing the task to the internet directly. **One active
Docker session per client IP is therefore supported.** Treat the deployment token as a secret and
use the endpoint in a trusted single-tenant CI/development environment; per-user tokens and mTLS
are the next hardening step.

### Compatibility notes

- Build, tag, push, image inspection, and BuildKit sessions are proxied. The implementation is
  validated with classic `DOCKER_BUILDKIT=0` and default BuildKit builds.
- `docker run` is not exposed by the gateway's resource allowlist. A container's published ports
  and bind mounts would refer to the MicroVM, not the caller's machine, so run support needs a
  separate design.
- The built image lives in the session's MicroVM. Push it before the session expires; it is not
  automatically copied back to the caller's local Docker daemon.

## Verification status

The compiler, worker, runtime, and CDK stack are implemented and compile together. The full
repository test suite passes when the pre-existing Testcontainers suites are excluded, as they
require a Docker socket that this sandbox does not provide. The MicroVM Docker build/push path is
**not yet verified against a deployed AWS MicroVM**; it requires an image built with the supplied
script and an end-to-end smoke test in an AWS account.
