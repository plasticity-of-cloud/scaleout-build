# Design: CodeBuild-compatible runner

**Status:** design implemented in [#113](https://github.com/plasticity-of-cloud/scaleout-build/pull/113);
this document remains the compatibility contract.

## 1. Summary

This document defines a **CodeBuild-compatible build runner** that executes a deliberately narrow,
validated subset of CodeBuild projects in the customer's own AWS account. It accepts a CodeBuild
project description and a buildspec, compiles them into an internal execution plan, and runs that
plan with AWS Step Functions, ECS Fargate, and Lambda MicroVMs.

It is a compatibility runner, not a claim that every CodeBuild project can be translated
transparently. Unsupported constructs fail validation with a named reason and, where possible, a
specific remediation. A build that happens to use a supported YAML shape must never silently receive
different semantics.

The two execution backends are selected **per job**, not per shell command:

- A job that does not require a Docker daemon runs on ECS Fargate.
- A job that requires a Docker daemon runs on Lambda MicroVM, with Docker build and push performed
  inside that VM.
- Step Functions Standard coordinates jobs, retries, timeouts, cancellation, and terminal status.

The unit of compatibility is a complete job with a stable workspace. Splitting an arbitrary shell
phase between Fargate and a MicroVM would break the filesystem, environment, and Docker-daemon
semantics that buildspecs assume.

## 2. Problem and product boundary

Teams with existing CodeBuild projects often want one or more of:

- isolated, ephemeral execution for untrusted pull-request code;
- Docker builds without operating a privileged, shared build fleet;
- explicit per-job compute placement and cost visibility; or
- a migration path that does not require rewriting every buildspec.

Reimplementing CodeBuild wholesale is not the goal. The product is an execution engine plus a
compatibility contract. CodeBuild remains the reference for the supported subset.

### Goals

1. Read a CodeBuild project description and buildspec without modifying either.
2. Reject unsupported constructs before starting billable work.
3. Preserve phase ordering, command order, environment, working directory, failure, `finally`,
   artifact, and report semantics for the supported subset.
4. Run ordinary jobs on Fargate and Docker-daemon jobs on Lambda MicroVM.
5. Keep source, logs, artifacts, and secrets in the customer's account.
6. Report one terminal result and useful logs to the caller, with a GitHub Checks adapter.
7. Make unsupported features and backend differences visible in the plan and in validation output.

### Non-goals for phase 1

- Full CodeBuild API compatibility or a drop-in replacement for `StartBuild`.
- CodePipeline, webhook, batch-build, reserved-capacity, or Lambda-compute compatibility.
- Windows images, GPU builds, custom AMAMI fleets, VPC-only builds, EFS, or local cache modes.
- Transparent emulation of CodeBuild managed images and `runtime-versions`.
- Transparent detection of `docker build`/`docker push` in arbitrary shell scripts.
- Cross-region artifact replication, long-term report analytics, or a report UI.
- Guaranteeing bit-for-bit reproducibility of build outputs.

## 3. User experience

The runner is exposed as a CLI in phase 1. The CLI is deliberately independent of the existing
Maven-plugin build API.

```bash
scaleout-codebuild validate \
  --project project.json \
  --buildspec buildspec.yml \
  --runner-config runner.json

scaleout-codebuild plan \
  --project project.json \
  --buildspec buildspec.yml \
  --runner-config runner.json \
  --output plan.json

scaleout-codebuild run \
  --project project.json \
  --buildspec buildspec.yml \
  --runner-config runner.json \
  --source ./src \
  --state-machine-arn arn:aws:states:... \
  --artifact-bucket my-runner-artifacts \
  --wait
```

- `validate` is offline and performs no AWS calls.
- `plan` performs validation and prints the exact jobs, phases, backend choices, artifact mappings,
  report mappings, and unsupported-feature diagnostics.
- `run` uploads the source and plan to S3, starts a Step Functions execution, and optionally waits
  for a terminal result. It never prints resolved secrets.

A small HTTP API may be added later for GitHub webhooks and other callers. It is not needed to make
the runner useful and is intentionally excluded from the first implementation.

### Project and runner configuration

`project.json` is the object returned by `aws codebuild batch-get-projects`. Phase 1 reads only the
following subset:

```json
{
  "name": "example",
  "source": { "type": "GITHUB", "buildspec": "buildspec.yml" },
  "artifacts": { "type": "S3", "location": "my-artifacts", "path": "builds" },
  "environment": {
    "type": "LINUX_CONTAINER",
    "image": "123456789012.dkr.ecr.eu-west-1.amazonaws.com/build-image:latest",
    "computeType": "BUILD_GENERAL1_MEDIUM",
    "privilegedMode": false,
    "environmentVariables": [
      { "name": "MAVEN_OPTS", "value": "-Xmx2g", "type": "PLAINTEXT" }
    ]
  },
  "serviceRole": "arn:aws:iam::123456789012:role/example",
  "timeoutInMinutes": 60,
  "logsConfig": {
    "cloudWatchLogs": { "groupName": "/codebuild/example", "streamName": "build" }
  }
}
```

`runner.json` contains settings that do not exist in a CodeBuild project:

```json
{
  "backend": "auto",
  "fargate": {
    "clusterArn": "arn:aws:ecs:...",
    "subnetIds": ["subnet-a"],
    "securityGroupIds": ["sg-a"],
    "taskExecutionRoleArn": "arn:aws:iam::...:role/runner-execution",
    "taskRoleArn": "arn:aws:iam::...:role/runner-task",
    "image": "123456789012.dkr.ecr.eu-west-1.amazonaws.com/runner:latest",
    "cpu": 4096,
    "memoryMiB": 8192,
    "architecture": "x86_64"
  },
  "microvm": {
    "imageArn": "arn:aws:lambda:...:microvm-image:codebuild-runner",
    "imageVersion": "1",
    "executionRoleArn": "arn:aws:iam::...:role/runner-microvm"
  },
  "artifacts": {
    "bucket": "my-runner-artifacts",
    "prefix": "runs"
  },
  "logs": {
    "groupName": "/scaleout-codebuild/runner"
  },
  "docker": {
    "repository": "123456789012.dkr.ecr.eu-west-1.amazonaws.com/my-app",
    "imageTag": "latest"
  },
  "security": {
    "allowedSecretArns": [
      "arn:aws:secretsmanager:eu-west-1:123456789012:secret:build/*"
    ],
    "allowedSsmParameterArns": [
      "arn:aws:ssm:eu-west-1:123456789012:parameter/build/*"
    ]
  },
  "github": {
    "checkName": "scaleout-codebuild"
  }
}
```

`backend` is one of `auto`, `fargate`, or `microvm`:

- `auto` selects MicroVM when `environment.privilegedMode` is true and Fargate otherwise.
- `fargate` rejects a project with `privilegedMode=true`.
- `microvm` runs the whole job on MicroVM, including its non-Docker phases.

This is a compatibility rule, not a heuristic that scans shell text. CodeBuild's `privilegedMode` is
the explicit signal that the project needs elevated container capabilities. A project that does not
set it but runs Docker commands is already relying on behavior outside the supported contract.

### Source

Phase 1 supports a local source directory for the CLI and an S3 source bundle for the worker. The
CLI packages the source as a zip while excluding `.git`, `target`, `node_modules`, and files matched
by a runner-configured exclusion list. The source digest is part of the run identity.

`git-credential-helper`, private Git submodules, multiple sources, and source-version/webhook
semantics are rejected. The caller must provide the source tree. This is a deliberate trust boundary:
the runner does not clone arbitrary repositories with a caller's credentials.

## 4. Compatibility contract

### Buildspec fields

| Field | Phase 1 behavior |
|---|---|
| `version` | Required; only `0.2` is accepted |
| `run-as` | Rejected; phase 1 runs as the image's configured user |
| `env.shell` | Rejected; the runner uses `/bin/bash` |
| `env.variables` | Supported; values are not secrets |
| `env.parameter-store` | Supported through SSM at worker start; values are masked. References must be allowed by `security.allowedSsmParameterArns` and the worker IAM role |
| `env.secrets-manager` | Supported through Secrets Manager at worker start; values are masked. References must be allowed by `security.allowedSecretArns` and the worker IAM role |
| `env.exported-variables` | Rejected; there is no CodePipeline integration |
| `env.git-credential-helper` | Rejected |
| `proxy` | Rejected |
| `batch` | Rejected; multi-job orchestration is a later phase |
| `phases.install` | Supported |
| `phases.pre_build` | Supported |
| `phases.build` | Supported |
| `phases.post_build` | Supported |
| `runtime-versions` | Rejected; the supplied runner image must contain the toolchain |
| `commands` | Supported, in order, in one persistent shell per job |
| `finally` | Supported; runs after the phase body, including a failed body |
| `on-failure: ABORT` | Supported |
| `on-failure: CONTINUE` | Supported with the status semantics below |
| `on-failure: RETRY*` | Rejected in phase 1 |
| `reports` | Supported for JUnit XML only; other formats are rejected |
| `artifacts` | Supported for S3 files, `base-directory`, `discard-paths`, `name`, `exclude-paths`, and secondary artifacts |
| `artifacts.enable-symlinks` | Rejected |
| `cache` | Rejected; a cache plan is future work |

Unknown top-level or phase fields are rejected, not ignored. This prevents a valid CodeBuild feature
from being mistaken for an unsupported no-op.

### Command and phase semantics

A job runs in one worker with one working directory. Commands are executed in order through a
persistent Bash process. `cd`, shell variables, and shell options therefore persist in the same way
they do for a version 0.2 buildspec. Each command's exit status is captured without replacing the
shell.

The worker, not Step Functions, owns command execution. Step Functions owns only job lifecycle. This
avoids a state-machine transition per command and keeps command ordering out of the 25,000-event
history budget.

Phase behavior:

1. `install`, `pre_build`, `build`, and `post_build` are considered in that order.
2. A command failure skips the remaining commands in that phase's `commands` block and runs its
   `finally` block.
3. If any command in the body or `finally` fails, the phase is failed.
4. `ABORT` stops the job immediately with a failed status, except that artifact/report collection is
   still attempted for outputs that exist.
5. `CONTINUE` records the phase failure, proceeds to the next eligible phase, and leaves the job
   failed at the end unless a later explicit compatibility rule says otherwise. The failure is not
erased by a successful later command.
6. With no explicit `on-failure`, the runner follows CodeBuild's transition model for the supported
   phases: once `build` has run, `post_build` and artifact/report collection are attempted even if
   `build` failed. `CODEBUILD_BUILD_SUCCEEDING` is `0` whenever any earlier phase failed.
7. A `post_build` failure fails the job. Artifact and report collection is always attempted after the
   normal phases, even when an earlier phase failed.

Rule 5 is intentionally stricter than "the last command exited zero." A caller that needs an
optional phase to be non-fatal can make that phase's own command succeed, as they would in a shell.

The following environment variables are provided: `CODEBUILD_BUILD_ID`, `CODEBUILD_BUILD_ARN`,
`CODEBUILD_BUILD_NUMBER`, `CODEBUILD_BUILD_SUCCEEDING`, `CODEBUILD_SRC_DIR`,
`CODEBUILD_START_TIME`, `CODEBUILD_RESOLVED_SOURCE_VERSION`, and `CODEBUILD_INITIATOR`. The values
are runner-defined and documented; CodeBuild-specific token formats are not fabricated.

Secrets are resolved inside the worker, not in the control plane, and are never stored in the plan or
run record. The worker masks exact secret values in its own log output. Masking is best-effort for
values shorter than four characters or transformed by the build, matching the practical limits of
CodeBuild's own masking.

### Reports and artifacts

Artifact paths are resolved against the workspace and must remain inside it. Absolute paths, `..`
escapes, and symlinks that leave the workspace are rejected. The worker supports the glob forms
specified in the compatibility table and uploads to:

```text
runs/<runId>/artifacts/<artifactIdentifier>/<path>
```

For the primary artifact the identifier is `primary`; secondary identifiers come from the
buildspec. `discard-paths=true` flattens paths; `false` preserves paths below `base-directory`.
Artifact upload is attempted even when the job failed, so test output and diagnostics survive.

JUnit XML reports are parsed into a runner-owned report model:

```text
runs/<prefix>/<runId>/reports/<reportGroup>/report.json
runs/<prefix>/<runId>/reports/<reportGroup>/raw/<file>
```

The report records total/passed/failed/skipped/error counts, durations, suite names, and test cases.
Malformed XML produces a failed report with a diagnostic, not a failed parse of the whole buildspec.
Phase 1 has no report UI and does not emulate CodeBuild's report-group ARNs.

## 5. Architecture

```text
Caller / GitHub adapter
        |
        v
Runner CLI --- uploads source + plan to S3
        |
        | StartExecution
        v
Step Functions Standard state machine
        |
        +--> Job: Fargate (ordinary job)
        |       ECS RunTask -> runner worker -> phase executor
        |
        +--> Job: Lambda MicroVM (Docker job)
        |       RunMicrovm -> runner worker + dockerd -> docker build/push
        |
        +--> status polling / cancellation / terminal aggregation
        |
        +--> S3: source, plans, workspaces, artifacts, reports, status
        +--> DynamoDB: run/job metadata and idempotency keys
        +--> CloudWatch Logs: worker output
        +--> ECR: images pushed by Docker jobs
```

### Components

**`scaleout-build-codebuild-runner`** — new Java module containing:

- buildspec model, YAML parser, strict validator;
- CodeBuild project/runner configuration model;
- execution-plan compiler and backend selector;
- Step Functions ASL renderer;
- CLI (`validate`, `plan`, `run`);
- worker entry point and phase executor;
- artifact/report collectors;
- S3 source/workspace/artifact storage;
- Lambda job dispatcher for Fargate and MicroVM.

**`scaleout-build-codebuild-infra`** — new CDK module containing the runner stack. It is deployed
independently of the native-build control plane and shares no DynamoDB table, S3 prefix, ECS task
role, log group, or state machine with it.

**`scaleout-build-codebuild-runner/docker/worker`** — container image built from the runner module.
It contains a JDK, Bash, Git, the runner worker JAR, and a small entrypoint. The Fargate image does
not start a Docker daemon.

**`scaleout-build-codebuild-runner/docker/microvm`** — MicroVM image definition based on the
worker image with `dockerd`, the Docker CLI, and the runner hook server. It is created with
`additionalOsCapabilities=["ALL"]` so the daemon can create the namespaces/mounts it needs inside
the MicroVM isolation boundary. The image is versioned and its ARN/version are runner configuration;
it is not built from caller input.

The native build agent is not reused. It encodes `BuildKind`, architecture, and native-image
semantics that are unrelated to buildspec execution.

## 6. Execution plan

The compiler turns the two JSON inputs and buildspec into an immutable plan. The plan is stored in
S3 before execution and is the only input the worker needs besides source and secrets references.

```json
{
  "schemaVersion": 1,
  "runId": "01J...",
  "jobId": "main",
  "projectName": "example",
  "backend": "fargate",
  "timeoutMinutes": 60,
  "source": { "bucket": "...", "key": "runs/.../source.zip" },
  "workspace": { "bucket": "...", "prefix": "runs/.../workspace/main" },
  "environment": {
    "variables": { "MAVEN_OPTS": "-Xmx2g" },
    "parameterStore": {},
    "secretsManager": {}
  },
  "phases": [
    { "name": "install", "commands": ["mvn -q -DskipTests install"] },
    { "name": "build", "commands": ["mvn test"], "onFailure": "CONTINUE" }
  ],
  "artifacts": { "files": ["target/*.jar"], "discardPaths": true },
  "reports": [],
  "docker": { "required": false },
  "image": ".../runner:latest",
  "cpu": 4096,
  "memoryMiB": 8192,
  "architecture": "x86_64",
  "logGroupName": "/scaleout-codebuild/runner",
  "storagePrefix": "runs"
}
```

Plans are deterministic for the same inputs except for `runId` and timestamps. They contain no
plaintext secret values and are size-bounded. The Step Functions input contains only the plan's S3
location, run ID, and job ID, keeping the 256 KB payload limit irrelevant.

## 7. Step Functions workflow

Phase 1 uses a **Standard** workflow, not Express: builds can exceed five minutes and must have an
auditable execution history. The state machine is deliberately small and does not poll in a tight
loop.

```text
StartJob (Lambda)
    |
    v
Wait 15 seconds
    |
    v
CheckJob (Lambda) ---- terminal SUCCEEDED ---> CollectResult -> Succeed
    |                     terminal FAILED ----> CollectResult -> Fail
    +---- not terminal ---> Wait
```

- `StartJob` chooses the backend from the plan and starts ECS `RunTask` or Lambda `RunMicrovm`.
  It writes the backend handle to the run record before returning.
- `CheckJob` reads the run record and the backend's authoritative state. If the worker has written a
  terminal status document, that document supplies exit code, phase results, artifact keys, and
  report keys. The backend state is a fallback for worker crashes.
- The wait interval is 15 seconds with bounded backoff. Polling is performed by a small number of
  Lambda invocations, not by Step Functions history events.
- A `Catch` on the whole job path invokes `CancelJob` and then fails the execution unless the
  worker had already reached `SUCCEEDED`. `StopExecution` is never treated as proof that the
  backend work stopped; the run remains `CANCELLING` until the backend confirms termination.
- The state machine has a fixed 24-hour upper bound. The per-run timeout is enforced by the worker
  and the reaper: the worker's phase budget starts when the worker starts (so source setup counts
  against it), and the backend is allowed a cleanup grace period before it is terminated.

The 25,000-event history limit is protected by keeping command and poll loops out of Step Functions.
If a future multi-job phase creates more than a few thousand transitions, the orchestrator must move
job scheduling into the control plane or use child executions rather than adding states.

### Backend mapping

**Fargate**

- One task per job, one essential container, `awsvpc`, public IP only when required for image/API
  access, no inbound security-group rules.
- The task definition is selected by the runner's image/CPU/memory configuration, not by a
  caller-supplied task definition ARN. The runner registers and reuses revisions keyed by a
  configuration hash tag; a deployment-provided task definition is the fallback when no runner
  image is configured.
- `RunTask` uses the configured cluster, subnets, security groups, execution role, task role,
  capacity provider strategy, and log configuration.
- The worker writes status to S3 and logs to CloudWatch. `StopTask` is used for cancellation.

**Lambda MicroVM**

- One MicroVM per Docker job, launched from the versioned runner image with
  `additionalOsCapabilities=["ALL"]` and the configured execution role.
- The `/run` hook starts the worker asynchronously and returns immediately. The worker starts
  `dockerd`, waits for it to become ready, runs the job's phases, performs `docker build`/`push`,
  writes status to S3, and terminates.
- `runHookPayload` carries only the plan S3 location, run/job IDs, and non-secret configuration.
- Idle and maximum lifetimes include the job timeout plus a cleanup allowance. The reaper calls
  `TerminateMicrovm`; this is a hard stop, unlike the native build path's Lambda Event Function
  backend.
- MicroVM is not used for a job that does not require it unless the caller forces that backend.

## 8. Worker protocol

The worker is a standalone Java process with two entry modes:

- `worker --plan s3://...` for Fargate;
- hook-server mode for MicroVM, where `/ready` and `/run` are implemented by the same process.

At start it:

1. Downloads the plan and source bundle.
2. Verifies the source digest and extracts into a clean workspace.
3. Resolves secret references and starts the persistent shell.
4. Runs phases and records phase results.
5. Collects artifacts and reports.
6. Writes `status.json` atomically to S3.
7. Exits with zero only when the job's terminal status is `SUCCEEDED`.

The status document is the worker's authoritative result:

```json
{
  "runId": "...",
  "jobId": "main",
  "status": "FAILED",
  "exitCode": 1,
  "startedAt": "...",
  "finishedAt": "...",
  "phases": [
    { "name": "build", "status": "FAILED", "exitCode": 1, "durationMillis": 1234 }
  ],
  "artifacts": [],
  "reports": [],
  "failureReason": "phase build failed with exit code 1"
}
```

`exitCode` is the last meaningful failing command's code, or 1 for runner-internal failures. A
worker crash without a status document is failed by the control plane after backend termination.

## 9. Data model and storage

The runner has its own DynamoDB table with `runId` as partition key and `jobId` as sort key. The
record stores:

- owner/caller identity, project name, source digest, backend;
- state `PENDING | STARTING | RUNNING | COLLECTING | SUCCEEDED | FAILED | CANCELLED | EXPIRED`;
- backend handle (ECS task ARN or MicroVM ID), plan S3 key, artifact/report prefixes;
- heartbeat, expiry, timestamps, phase summaries, and idempotency key.

Records use a 14-day TTL after terminal state. The S3 bucket uses `RETAIN`, versioning, block-public-
access, and TLS-only access. Data is namespaced as:

```text
runs/<runId>/plan.json
runs/<runId>/source.zip
runs/<prefix>/<runId>/workspace/<jobId>/...
runs/<prefix>/<runId>/status/<jobId>.json
runs/<prefix>/<runId>/artifacts/<artifactIdentifier>/...
runs/<prefix>/<runId>/reports/<reportGroup>/...
```

There is no shared workspace between jobs in phase 1. A future multi-job phase may add explicit
artifact dependencies, but it must not make one job's mutable filesystem another job's implicit input.

## 10. Security and trust boundaries

- The control plane never accepts a caller-supplied cluster, task definition, role, bucket, image,
  MicroVM image, or state-machine ARN. Those are deployment configuration.
- Callers provide source and buildspec content. They do not select IAM roles or network placement.
- The Fargate task role can read and write objects in the runner bucket but cannot list the bucket,
  mutate run records, or delete objects. Run prefixes are a naming convention, not a tenant
  boundary: a deployment must be dedicated to one trust level, and untrusted fork code must never
  share it with release jobs.
- The MicroVM execution role has the same data-plane restrictions plus ECR push permissions only for
  repositories explicitly allowed by runner configuration. It cannot push to arbitrary registries
  through runner credentials.
- Secret references are denied unless the operator lists them in `runner.json` under
  `security.allowedSecretArns` or `security.allowedSsmParameterArns` and grants the matching IAM
  permissions. Secret values are resolved in the worker, never written to plans, run records, or
  MicroVM payloads, and are masked best-effort in logs/status. GitHub Check output contains the run
  ID, phase summary, and log URL, not environment dumps.
- Untrusted fork code must not run with the same credentials as trusted release jobs. Phase 1 uses
  separate runner deployments/roles for those trust levels and rejects fork-triggered runs in the
  trusted deployment.
- A Docker job's daemon runs inside its own MicroVM. There is no shared privileged Docker socket.
- Artifact/report paths are normalized and constrained to the workspace; uploaded symlinks are not
  followed outside it.
- The GitHub adapter is optional in phase 1 and must verify webhook signatures before creating a run.

## 11. Observability and caller-visible results

Each job streams stdout/stderr to CloudWatch Logs with run/job/phase labels. The control plane keeps
only phase summaries and terminal state. A caller can retrieve:

- current run/job state;
- phase status and duration;
- backend handle for operator troubleshooting;
- artifact and report S3 keys;
- a CloudWatch log link or a bounded tail;
- GitHub Check conclusion (`success`, `failure`, `cancelled`, or `timed_out`).

The runner does not claim log masking is perfect. It redacts configured secret values and known
credential environment keys, and the documentation says transformed secrets may still be visible.

## 12. Cost model

Fargate is the default for ordinary jobs because it is cheaper for sustained CPU-bound work. A
MicroVM is selected for Docker jobs because isolation and daemon compatibility are the point, not
because it is automatically cheaper.

Cost per successful build is measured as:

```text
compute for all attempts
+ EBS/snapshot/storage
+ ECR storage and data transfer
+ CloudWatch logs
+ Step Functions transitions
+ control-plane Lambda
+ idle/warm capacity, if any
+ failed/cancelled attempts
```

No warm MicroVM pool is part of phase 1. A benchmark must include image pull, source extraction,
secret resolution, artifact upload, and cleanup. Spot interruption and retry costs are reported
separately from on-demand fallback.

## 13. Failure handling and idempotency

- `run` accepts a caller-provided idempotency key. Repeating the same key returns the existing run
  instead of starting a duplicate.
- Starting a backend job and writing its handle is one idempotent operation keyed by run/job. If the
  handle write fails after launch, the reaper discovers the backend resource by tags.
- Every backend resource is tagged with `scaleout:runId`, `scaleout:jobId`, and
  `scaleout:runner=codebuild-compatible`.
- Cancellation is idempotent and asynchronous: stop is requested, then confirmed through backend
  state and worker status.
- A control-plane crash does not leave the backend running forever. The reaper uses absolute expiry
  and heartbeat, and terminates untagged resources only when the ownership tag matches this runner.
- A Step Functions failure is not itself a terminal backend result. The run record records the
  control-plane error and cancellation attempt.

## 14. CLI and API error model

Validation errors are structured and stable:

```json
{
  "valid": false,
  "diagnostics": [
    {
      "code": "UNSUPPORTED_BUILDSPEC_FIELD",
      "path": "phases.build.runtime-versions",
      "message": "runtime-versions is not supported; use a runner image containing the toolchain"
    }
  ]
}
```

`validate` exits 2 for validation errors, 1 for internal errors, and 0 for success. `run` refuses to
start when diagnostics contain an error. Warnings, such as an image that is likely not runner-ready,
are separate and never silently become errors after execution starts.

## 15. Implementation plan

### Milestone 1 — offline compiler

- Buildspec model, strict YAML parser, validation diagnostics.
- CodeBuild project and runner configuration models.
- Deterministic execution-plan compiler and backend selector.
- `validate` and `plan` CLI commands.
- Step Functions ASL renderer with a fixed state-machine shape.

### Milestone 2 — Fargate execution

- Worker phase executor, persistent shell, artifact/report collection.
- Source upload and S3 storage layout.
- Runner job dispatcher, run records, heartbeat, reaper.
- Fargate task definitions and runner container image.
- `run --wait`, CloudWatch logs, and terminal status.

### Milestone 3 — MicroVM Docker execution

- Versioned Docker-builder MicroVM image with dockerd and hook server.
- MicroVM launch/poll/terminate implementation.
- Explicit ECR login/build/push path and image digest in status.
- Docker-job integration tests against a disposable ECR repository.

### Milestone 4 — GitHub adapter and hardening

- Webhook signature verification and Check Runs API reporting.
- Trusted/untrusted deployment separation.
- Failure injection for worker crash, backend loss, cancellation, and orphan cleanup.
- Differential tests against CodeBuild for the supported subset.

## 16. Acceptance criteria

The implementation is not complete until all of the following are demonstrated:

1. A buildspec using supported phases, environment, `finally`, and `on-failure` produces the same
   success/failure result as the documented runner semantics.
2. A Fargate job can compile a non-Docker project, upload artifacts, publish JUnit results, and
   survive a build-phase failure long enough to run `post_build` and collection.
3. A Docker job builds and pushes an image to an allowed ECR repository from a MicroVM, returns the
   image digest, and leaves no MicroVM behind after success, failure, or cancellation.
4. Unsupported fields fail before any AWS launch and identify the field and remediation.
5. Secrets never appear in plans, run records, or test logs.
6. Killing the control plane during a job does not leave an untracked ECS task or MicroVM.
7. A GitHub Check reports the terminal conclusion for a test repository.
8. The supported subset is published and no document claims full CodeBuild compatibility.

## 17. Principal risks

- **Semantic drift:** CodeBuild has many edge cases. Mitigation: strict subset, differential tests,
  and explicit diagnostics rather than best-effort behavior.
- **Workspace handoff:** Moving between backends breaks filesystem continuity. Mitigation: one job
  runs entirely on one backend; no phase-level splitting.
- **Docker image/cache performance:** Cold MicroVMs and empty layer caches can erase any saving.
  Mitigation: benchmark before optimizing; never share a privileged daemon between trust domains.
- **Cost surprises:** MicroVM is a premium backend. Mitigation: Fargate default, per-job backend
  visibility, and cost-per-successful-build reporting.
- **Orphaned compute:** Any launcher can outlive its controller. Mitigation: tags, heartbeat,
  absolute expiry, reaper, and cancellation tests.
- **False transparency:** The runner may look compatible until a project uses an unsupported
  feature. Mitigation: fail before launch and make the compatibility matrix part of the CLI output.
## 18. Implementation notes

The initial implementation is in
[#113](https://github.com/plasticity-of-cloud/scaleout-build/pull/113). It covers milestones 1 and
2 and the code paths for milestone 3. The Fargate path, parser/compiler, CLI, worker, artifact and
report handling, Step Functions orchestration, reaper, and CDK stack are implemented and compile
together.

The following are explicitly **not yet verified** and must not be read as production-ready:

- The Docker-builder MicroVM image has not been built and exercised against a real MicroVM, so
  `dockerd` startup, nested networking, ECR push, and digest reporting remain integration risks.
- A differential test suite against CodeBuild itself has not been run.
- The worker role's bucket-wide object access is a trust-domain boundary, not a per-run isolation
  mechanism. A multi-tenant deployment needs per-run credential scoping or separate accounts.
- The GitHub adapter is CLI-driven; webhook ingestion is not implemented.

The first production gate is therefore a single-account, single-trust-domain pilot with a real
CodeBuild project, not a claim of transparent compatibility for arbitrary projects.
