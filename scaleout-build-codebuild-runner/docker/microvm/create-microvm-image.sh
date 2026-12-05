#!/usr/bin/env bash
# Build and submit the Docker-builder Lambda MicroVM image.
#
# The image is the caller-independent, versioned runner image described in
# docs/design/codebuild-compatible-runner.md section 5. It is built once per runner release; a
# buildspec never supplies it.
#
# Required environment:
#   AWS_REGION                    Region to build the image in (Lambda MicroVMs are regional).
#   MICROVM_BUILD_ROLE_ARN        Role the MicroVM image builder assumes. Trust policy must allow
#                                 lambda.amazonaws.com sts:AssumeRole and sts:TagSession; it needs
#                                 read access to MICROVM_ARTIFACT_BUCKET and CloudWatch Logs
#                                 write access. See README.md for an example.
#   MICROVM_ARTIFACT_BUCKET       Bucket for the code-artifact ZIP (the runner bucket works).
#
# Optional environment:
#   MICROVM_IMAGE_NAME            Default: scaleout-codebuild-runner
#   MICROVM_BASE_IMAGE_ARN        Default: arn:aws:lambda:$AWS_REGION:aws:microvm-image:al2023-1
#   MICROVM_MINIMUM_MEMORY_MIB    Default: 4096 (valid: 512/1024/2048/4096/8192)
#   MICROVM_CPU_ARCHITECTURE     Default: ARM_64 (use X86_64 with base image version 3+)
#   MICROVM_ARTIFACT_PREFIX       Default: microvm-images
#   MICROVM_WAIT                  Default: true; poll until the build reaches a terminal state
#
# The resulting image ARN and version are printed and must be passed to the runner stack as
#   -c microvmImageArn=... -c microvmImageVersion=...
set -euo pipefail

: "${AWS_REGION:?set AWS_REGION}"
: "${MICROVM_BUILD_ROLE_ARN:?set MICROVM_BUILD_ROLE_ARN}"
: "${MICROVM_ARTIFACT_BUCKET:?set MICROVM_ARTIFACT_BUCKET}"

IMAGE_NAME="${MICROVM_IMAGE_NAME:-scaleout-codebuild-runner}"
BASE_IMAGE_ARN="${MICROVM_BASE_IMAGE_ARN:-arn:aws:lambda:${AWS_REGION}:aws:microvm-image:al2023-1}"
MINIMUM_MEMORY_MIB="${MICROVM_MINIMUM_MEMORY_MIB:-4096}"
CPU_ARCHITECTURE="${MICROVM_CPU_ARCHITECTURE:-ARM_64}"
ARTIFACT_PREFIX="${MICROVM_ARTIFACT_PREFIX:-microvm-images}"
WAIT_FOR_BUILD="${MICROVM_WAIT:-true}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUNNER_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
RUNNER_JAR="$RUNNER_ROOT/target/scaleout-build-codebuild-runner.jar"

if [[ ! -f "$RUNNER_JAR" ]]; then
    echo "Runner jar not found at $RUNNER_JAR" >&2
    echo "Build it first: mvn -f $RUNNER_ROOT/pom.xml -DskipTests package" >&2
    exit 1
fi

for command in aws zip; do
    if ! command -v "$command" >/dev/null 2>&1; then
        echo "Required command not found: $command" >&2
        exit 1
    fi
done

work_dir="$(mktemp -d)"
trap 'rm -rf "$work_dir"' EXIT

# The code-artifact ZIP is the build context. Keep the same target/ and docker/microvm/ layout
# the Dockerfile expects for a local `docker build -f docker/microvm/Dockerfile .`, so one file
# serves both paths.
mkdir -p "$work_dir/target" "$work_dir/docker/microvm"
cp "$RUNNER_ROOT/docker/microvm/Dockerfile" "$work_dir/Dockerfile"
cp "$RUNNER_ROOT/docker/microvm/microvm-entrypoint.sh" "$work_dir/docker/microvm/"
cp "$RUNNER_JAR" "$work_dir/target/"
(
    cd "$work_dir"
    zip -qr artifact.zip Dockerfile target docker
)

artifact_key="${ARTIFACT_PREFIX%/}/${IMAGE_NAME}/$(date -u +%Y%m%dT%H%M%SZ).zip"
echo "Uploading code artifact to s3://${MICROVM_ARTIFACT_BUCKET}/${artifact_key}"
aws s3 cp "$work_dir/artifact.zip" \
    "s3://${MICROVM_ARTIFACT_BUCKET}/${artifact_key}" --region "$AWS_REGION"

cat > "$work_dir/create-request.json" <<JSON
{
  "name": "${IMAGE_NAME}",
  "baseImageArn": "${BASE_IMAGE_ARN}",
  "buildRoleArn": "${MICROVM_BUILD_ROLE_ARN}",
  "codeArtifact": {
    "uri": "s3://${MICROVM_ARTIFACT_BUCKET}/${artifact_key}"
  },
  "hooks": {
    "port": 9000,
    "microvmImageHooks": {
      "ready": "ENABLED",
      "readyTimeoutInSeconds": 120,
      "validate": "ENABLED",
      "validateTimeoutInSeconds": 180
    },
    "microvmHooks": {
      "run": "ENABLED",
      "runTimeoutInSeconds": 30
    }
  },
  "resources": [
    {
      "minimumMemoryInMiB": ${MINIMUM_MEMORY_MIB}
    }
  ],
  "cpuConfigurations": [
    {
      "architecture": "${CPU_ARCHITECTURE}"
    }
  ],
  "additionalOsCapabilities": ["ALL"]
}
JSON

echo "Creating MicroVM image ${IMAGE_NAME} with additionalOsCapabilities=[ALL]"
create_output="$(aws lambda-microvms create-microvm-image \
    --region "$AWS_REGION" \
    --cli-input-json "file://$work_dir/create-request.json" \
    --query '[imageArn,imageVersion]' --output text)"
echo "$create_output"
read -r image_arn image_version <<< "$create_output"
[[ "$image_arn" == "None" ]] && image_arn=""
[[ "$image_version" == "None" ]] && image_version=""

if [[ "$WAIT_FOR_BUILD" == "true" && -n "$image_version" ]]; then
    echo "Waiting for image version ${image_version} to become ready..."
    for _ in $(seq 1 80); do
        state="$(aws lambda-microvms get-microvm-image-build \
            --region "$AWS_REGION" \
            --image-identifier "$IMAGE_NAME" \
            --image-version "$image_version" \
            --query 'buildState' --output text 2>/dev/null || true)"
        echo "  build state: ${state:-unknown}"
        if [[ -z "$state" ]]; then
            echo "This AWS CLI cannot query the image build state; not waiting." >&2
            echo "Re-run with a CLI that supports lambda-microvms, or check the console." >&2
            break
        fi
        case "$state" in
            CREATED|UPDATED|READY|SUCCEEDED)
                break
                ;;
            *FAILED|FAILED)
                echo "MicroVM image build failed" >&2
                exit 1
                ;;
        esac
        sleep 30
    done
fi

echo
echo "MicroVM image submitted."
[[ -n "$image_arn" ]] && echo "  image ARN:     $image_arn"
[[ -n "$image_version" ]] && echo "  image version: $image_version"
echo
echo "Deploy the runner stack with:"
echo "  -c microvmImageArn=${image_arn:-<image-arn>}" \
    "-c microvmImageVersion=${image_version:-<image-version>}"