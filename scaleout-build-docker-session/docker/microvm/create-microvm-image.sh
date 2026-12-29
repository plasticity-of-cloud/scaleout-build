#!/usr/bin/env bash
# Packages and submits the Docker MicroVM application layer to Lambda MicroVMs.
# Required: AWS_REGION, MICROVM_BUILD_ROLE_ARN, MICROVM_ARTIFACT_BUCKET.
set -euo pipefail

: "${AWS_REGION:?set AWS_REGION}"
: "${MICROVM_BUILD_ROLE_ARN:?set MICROVM_BUILD_ROLE_ARN}"
: "${MICROVM_ARTIFACT_BUCKET:?set MICROVM_ARTIFACT_BUCKET}"

IMAGE_NAME="${MICROVM_IMAGE_NAME:-scaleout-docker-session}"
BASE_IMAGE_ARN="${MICROVM_BASE_IMAGE_ARN:-arn:aws:lambda:${AWS_REGION}:aws:microvm-image:al2023-1}"
MINIMUM_MEMORY_MIB="${MICROVM_MINIMUM_MEMORY_MIB:-4096}"
ARTIFACT_PREFIX="${MICROVM_ARTIFACT_PREFIX:-microvm-images}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
JAR="$MODULE_ROOT/target/docker-session.jar"

[[ -f "$JAR" ]] || { echo "Build first: mvn -pl scaleout-build-docker-session -am package -DskipTests" >&2; exit 1; }
command -v aws >/dev/null || { echo "aws CLI is required" >&2; exit 1; }
command -v zip >/dev/null || { echo "zip is required" >&2; exit 1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/target" "$work/docker/microvm"
cp "$SCRIPT_DIR/Dockerfile" "$work/Dockerfile"
cp "$SCRIPT_DIR/entrypoint.sh" "$work/docker/microvm/"
cp "$JAR" "$work/target/docker-session.jar"
(cd "$work" && zip -qr artifact.zip Dockerfile target docker)
key="${ARTIFACT_PREFIX%/}/${IMAGE_NAME}/$(date -u +%Y%m%dT%H%M%SZ).zip"
aws s3 cp "$work/artifact.zip" "s3://${MICROVM_ARTIFACT_BUCKET}/${key}" --region "$AWS_REGION" >&2

cat >"$work/request.json" <<JSON
{
  "name": "${IMAGE_NAME}",
  "baseImageArn": "${BASE_IMAGE_ARN}",
  "buildRoleArn": "${MICROVM_BUILD_ROLE_ARN}",
  "codeArtifact": { "uri": "s3://${MICROVM_ARTIFACT_BUCKET}/${key}" },
  "hooks": {
    "port": 9000,
    "microvmImageHooks": {
      "ready": "ENABLED", "readyTimeoutInSeconds": 120,
      "validate": "ENABLED", "validateTimeoutInSeconds": 120
    },
    "microvmHooks": { "run": "ENABLED", "runTimeoutInSeconds": 30 }
  },
  "resources": [{ "minimumMemoryInMiB": ${MINIMUM_MEMORY_MIB} }],
  "cpuConfigurations": [{ "architecture": "ARM_64" }],
  "additionalOsCapabilities": ["ALL"]
}
JSON

aws lambda-microvms create-microvm-image --region "$AWS_REGION" \
  --cli-input-json "file://$work/request.json" \
  --query '[imageArn,imageVersion]' --output text > "$work/create-microvm-image.out"
read -r image_arn image_version < "$work/create-microvm-image.out"
if [[ -z "$image_arn" || -z "$image_version" || "$image_arn" == "None" || "$image_version" == "None" ]]; then
  echo "CreateMicrovmImage returned no image ARN/version" >&2
  exit 1
fi
if [[ "${MICROVM_WAIT:-true}" == "true" ]]; then
  echo "Waiting for image build and active version..." >&2
  for _ in $(seq 1 120); do
    state=$(aws lambda-microvms list-microvm-image-builds --region "$AWS_REGION" \
      --image-identifier "$image_arn" --image-version "$image_version" \
      --query 'items[0].buildState' --output text 2>/dev/null || true)
    active=$(aws lambda-microvms get-microvm-image --region "$AWS_REGION" \
      --image-identifier "$image_arn" \
      --query 'latestActiveImageVersion' --output text 2>/dev/null || true)
    echo "  build state: ${state:-unknown}, active version: ${active:-none}" >&2
    case "$state" in
      *FAILED|FAILED) echo "MicroVM image build failed" >&2; exit 1 ;;
    esac
    if [[ "$state" == "SUCCESSFUL" && "$active" == "$image_version" ]]; then
      break
    fi
    sleep 15
  done
  [[ "${state:-}" == "SUCCESSFUL" && "${active:-}" == "$image_version" ]] || {
    echo "Timed out waiting for active MicroVM image version" >&2; exit 1; }
fi

cat "$work/create-microvm-image.out"
