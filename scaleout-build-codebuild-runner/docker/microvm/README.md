# Docker-builder MicroVM image

This directory produces the versioned Lambda MicroVM image used for buildspec jobs whose
CodeBuild project sets `environment.privilegedMode=true`. It contains the same runner jar as the
Fargate worker, plus `dockerd`, the Docker CLI, and the runner hook server. It is built once per
runner release; callers never supply the image.

## Why `additionalOsCapabilities=[ALL]` is required

`dockerd` must create network/mount namespaces and mount overlay filesystems inside the MicroVM.
Lambda MicroVMs gate those operations behind `additionalOsCapabilities`; without `["ALL"]` the
daemon starts (at best) without a usable storage driver and every `docker build` fails. The
capability is granted to the isolated MicroVM, not to a shared privileged Docker host: each Docker
job gets its own MicroVM, as required by `docs/design/codebuild-compatible-runner.md` section 10.

## Files

- `Dockerfile` — application layer (JDK, Docker daemon/CLI, AWS CLI, runner jar, hook server).
  The managed AL2023 MicroVM base image is supplied separately with `--base-image-arn`. The image
  defaults to ARM64; set `MICROVM_CPU_ARCHITECTURE=X86_64` with a base image version that supports
  x86-64 (version 3 or later) to build an x86-64 image.
- `microvm-entrypoint.sh` — starts `dockerd`, waits for it, then execs the runner's
  `hook-server` on port 9000 (`/ready`, `/validate`, `/run`). `dockerd` listens on both the local
  Unix socket and TCP 8080. The TCP listener is reachable only through the MicroVM's authenticated
  HTTP ingress; the local Scaleout proxy uses a port-scoped token for 8080 and never exposes 9000.
- `create-microvm-image.sh` — packages the Dockerfile, entrypoint and runner jar as a code-artifact
  ZIP, uploads it, and calls `CreateMicrovmImage` with
  `additionalOsCapabilities: ["ALL"]`.

## Build the image

From the repository root:

```bash
# 1. Build the runner jar (and, for Fargate, the worker image if desired).
mvn -f scaleout-build-codebuild-runner/pom.xml -DskipTests package

# 2. Build and submit the MicroVM image.
export AWS_REGION=eu-west-1
export MICROVM_ARTIFACT_BUCKET="$(aws cloudformation describe-stacks \
  --stack-name ScaleoutBuildCodeBuildRunner \
  --query "Stacks[0].Outputs[?OutputKey=='RunnerBucketName'].OutputValue" --output text)"
export MICROVM_BUILD_ROLE_ARN=arn:aws:iam::123456789012:role/scaleout-codebuild-microvm-build

./scaleout-build-codebuild-runner/docker/microvm/create-microvm-image.sh
```

The script prints the image ARN and version. Deploy the runner stack with:

```bash
mvn -f scaleout-build-codebuild-infra/pom.xml -DskipTests package
cdk deploy -c microvmImageArn=<image-arn> -c microvmImageVersion=<image-version>
```

The stack creates the MicroVM **execution** role and passes it to `RunMicrovm`. It deliberately
does not create the image **build** role: the image must exist before its ARN can be supplied as
context.

### Example build role

The build role is separate from the runner stack so the image can be built before the stack is
deployed. It needs the Lambda MicroVM trust policy (including `sts:TagSession`), read access to
the artifact bucket, and log write access:

```bash
cat > trust.json <<'JSON'
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Principal": {"Service": "lambda.amazonaws.com"},
      "Action": ["sts:AssumeRole", "sts:TagSession"]
    }
  ]
}
JSON

aws iam create-role \
  --role-name scaleout-codebuild-microvm-build \
  --assume-role-policy-document file://trust.json

aws iam put-role-policy \
  --role-name scaleout-codebuild-microvm-build \
  --policy-name build \
  --policy-document file://build-policy.json
```

`build-policy.json` should grant `s3:GetObject`/`s3:ListBucket` on the artifact bucket and
`logs:CreateLogGroup`, `logs:CreateLogStream`, `logs:PutLogEvents` for the build logs.

## Manual equivalent

If the AWS CLI version in use does not yet expose `lambda-microvms create-microvm-image`, the same
request can be made with the `lambdamicrovms` SDK. The important field is:

```java
CreateMicrovmImageRequest.builder()
    // ...name, baseImageArn, buildRoleArn, codeArtifact, hooks, resources...
    .additionalOsCapabilities(List.of("ALL"))
    .build();
```

The exact request JSON used by the script is in `create-microvm-image.sh`; it mirrors the SDK
model (`hooks.port`, `microvmImageHooks`, `microvmHooks`, `resources.minimumMemoryInMiB`,
`additionalOsCapabilities`).

## Local smoke test

The MicroVM image can be built as a normal container image from the runner module root:

```bash
mvn -f scaleout-build-codebuild-runner/pom.xml -DskipTests package
docker build -f scaleout-build-codebuild-runner/docker/microvm/Dockerfile \
  -t scaleout-codebuild-microvm scaleout-build-codebuild-runner
```

Running it locally requires `--privileged` for `dockerd`; that flag is only a local testing
substitute for the MicroVM's granted OS capabilities. Fargate never runs this image.