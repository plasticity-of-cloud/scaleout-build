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

## Local-proxy Docker sessions

The runner stack also supports remote Docker builds without running a public Docker endpoint. A
local proxy (in the standalone `scaleout` CLI and in the Maven plugin) connects directly to a
dedicated MicroVM's HTTPS ingress:

```
Docker CLI → loopback proxy → MicroVM HTTPS endpoint → dockerd
```

For non-Maven users:

```bash
scaleout docker run \
  --function-arn "$DOCKER_SESSION_FUNCTION_ARN" \
  -- docker build -t registry.example.com/app:1.0 .

# A shell keeps one session for build + push:
scaleout docker run \
  --function-arn "$DOCKER_SESSION_FUNCTION_ARN" \
  -- sh -c 'docker build -t app:1.0 . && docker push app:1.0'
```

For Maven users, the plugin offers a direct `docker-build` goal and a `docker-proxy` /
`docker-proxy-stop` pair for existing Docker Maven plugins. The proxy exposes
`${scaleout.docker.host}` for a `<dockerHost>` configuration.

The session Lambda is control-plane only: it starts the MicroVM, mints port-scoped ingress tokens,
and closes the session. Docker build bytes and BuildKit `/grpc` / `/session` streams never pass
through Lambda. There is no ECS gateway, NLB, ACM certificate, deployment token, or client-IP
session binding in this design.

`DockerSessionFunctionArn` is emitted by the stack when `microvmImageArn` and
`microvmImageVersion` are configured. Callers need only `lambda:InvokeFunction` on that function;
see `docs/iam/kiro-docker-build-test.md`. Session ids are random bearer capabilities for the
short-lived session; grant invocation only to trusted principals.

## Container images

- `docker/worker/Dockerfile` — Fargate worker. No Docker daemon; ordinary jobs only.
- `docker/microvm/` — Docker-builder MicroVM image. See its README for the image-build role and
  `additionalOsCapabilities=["ALL"]` requirement.

The MicroVM image is built separately and supplied to the CDK stack through `microvmImageArn` and
`microvmImageVersion`. This is a deployment-time choice; buildspec callers cannot select an image.

## Verification status

The compiler, worker, runtime, and CDK stack are implemented and compile together. The full
repository test suite passes when the pre-existing Testcontainers suites are excluded, as they
require a Docker socket that this sandbox does not provide. The MicroVM Docker build/push path is
**not yet verified against a deployed AWS MicroVM**; it requires an image built with the supplied
script and an end-to-end smoke test in an AWS account.
