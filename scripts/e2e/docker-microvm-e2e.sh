#!/usr/bin/env bash
# Deployed-AWS end-to-end coverage for Docker sessions on Lambda MicroVMs.
# See docs/design/microvm/docker-support/e2e-test-coverage/README.md.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
REGION="${AWS_REGION:?set AWS_REGION}"
RUN_ID="${RUN_ID:-$(date -u +%Y%m%d%H%M%S)}"
STACK="${STACK_NAME:-ScaleoutBuildDockerMicroVm}"
MAX_SECONDS="${MAX_SECONDS:-600}"
KEEP_STACK="${KEEP_STACK:-false}"
RUN_IAM_ISOLATION="${RUN_IAM_ISOLATION:-true}"
RUN_ABANDONMENT="${RUN_ABANDONMENT:-true}"
KEEP_IMAGE="${KEEP_IMAGE:-false}"
ARTIFACTS="$ROOT/e2e-artifacts/$RUN_ID"
mkdir -p "$ARTIFACTS"
exec > >(tee -a "$ARTIFACTS/run.log") 2>&1

log() { printf '\n==> %s\n' "$*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
ORIGINAL_AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID-}"
ORIGINAL_AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY-}"
ORIGINAL_AWS_SESSION_TOKEN="${AWS_SESSION_TOKEN-}"
restore_credentials() {
  if [[ -n "$ORIGINAL_AWS_ACCESS_KEY_ID" ]]; then
    export AWS_ACCESS_KEY_ID="$ORIGINAL_AWS_ACCESS_KEY_ID"
    export AWS_SECRET_ACCESS_KEY="$ORIGINAL_AWS_SECRET_ACCESS_KEY"
    export AWS_SESSION_TOKEN="$ORIGINAL_AWS_SESSION_TOKEN"
  else
    unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN
  fi
}
ACCOUNT="$(aws sts get-caller-identity --query Account --output text)"
CALLER_ARN="$(aws sts get-caller-identity --query Arn --output text)"
ECR_REPO="scaleout-docker-e2e-${RUN_ID,,}"
ECR_URI="$ACCOUNT.dkr.ecr.$REGION.amazonaws.com/$ECR_REPO"
export ECR_URI
WORK="$(mktemp -d)"
CREATED_ROLES=()
CREATED_USERS=()
cleanup() {
  status=$?
  log "Cleanup (exit $status)"
  restore_credentials
  for role in "${CREATED_ROLES[@]:-}"; do
    aws iam delete-role-policy --role-name "$role" --policy-name test >/dev/null 2>&1 || true
    aws iam delete-role --role-name "$role" >/dev/null 2>&1 || true
  done
  for user in "${CREATED_USERS[@]:-}"; do
    for key in $(aws iam list-access-keys --user-name "$user" --query 'AccessKeyMetadata[].AccessKeyId' --output text 2>/dev/null); do
      aws iam delete-access-key --user-name "$user" --access-key-id "$key" >/dev/null 2>&1 || true
    done
    aws iam delete-user-policy --user-name "$user" --policy-name test >/dev/null 2>&1 || true
    aws iam delete-user --user-name "$user" >/dev/null 2>&1 || true
  done
  aws ecr delete-repository --repository-name "$ECR_REPO" --force --region "$REGION" >/dev/null 2>&1 || true
  if [[ "$KEEP_STACK" != "true" ]]; then
    bucket=$(aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
      --query "Stacks[0].Outputs[?OutputKey=='DockerMicrovmArtifactsBucketName'].OutputValue" \
      --output text 2>/dev/null || true)
    if [[ -n "$bucket" && "$bucket" != "None" ]]; then
      aws s3 rm "s3://$bucket" --recursive >/dev/null 2>&1 || true
    fi
    (cd "$ROOT/scaleout-build-docker-infra" && npx cdk destroy "$STACK" --force \
      -c dockerMicrovmImageArn="${IMAGE_ARN:-none}" \
      -c dockerMicrovmImageVersion="${IMAGE_VERSION:-none}" >/dev/null 2>&1) || true
    if [[ -n "$bucket" && "$bucket" != "None" ]]; then
      aws s3api delete-bucket --bucket "$bucket" --region "$REGION" >/dev/null 2>&1 || true
    fi
    if [[ "$KEEP_IMAGE" != "true" && "${IMAGE_ARN:-}" == arn:* ]]; then
      aws lambda-microvms delete-microvm-image --image-identifier "$IMAGE_ARN" \
        --region "$REGION" >/dev/null 2>&1 || true
    fi
  fi
  rm -rf "$WORK"
  exit "$status"
}
trap cleanup EXIT

log "Build artifacts"
mvn -B -q -pl scaleout-build-docker-session,scaleout-build-cli -am package -DskipTests
CLI=(java -jar "$ROOT/scaleout-build-cli/target/scaleout-build-cli-1.0.1.jar" --region "$REGION")

if [[ -n "${REUSE_IMAGE_ARN:-}" && -n "${REUSE_IMAGE_VERSION:-}" ]]; then
  log "Reusing Docker MicroVM image $REUSE_IMAGE_ARN:$REUSE_IMAGE_VERSION"
  IMAGE_ARN="$REUSE_IMAGE_ARN"
  IMAGE_VERSION="$REUSE_IMAGE_VERSION"
else
  log "DMS-E2E-01: bootstrap deploy"
  (cd "$ROOT/scaleout-build-docker-infra" && npx cdk deploy "$STACK" --require-approval never \
    -c dockerSessionMaximumSeconds="$MAX_SECONDS" >/dev/null)
  BUCKET=$(aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
    --query "Stacks[0].Outputs[?OutputKey=='DockerMicrovmArtifactsBucketName'].OutputValue" --output text)
  BUILD_ROLE=$(aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
    --query "Stacks[0].Outputs[?OutputKey=='DockerMicrovmImageBuildRoleArn'].OutputValue" --output text)
  [[ "$BUCKET" != "None" && "$BUILD_ROLE" != "None" ]] || fail "bootstrap outputs missing"
  if aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
    --query "Stacks[0].Outputs[?OutputKey=='DockerSessionFunctionArn'].OutputValue" --output text | grep -q .; then
    fail "session function exists before image context"
  fi

  log "Build and wait for Docker MicroVM image"
  read -r IMAGE_ARN IMAGE_VERSION < <(
    AWS_REGION="$REGION" MICROVM_IMAGE_NAME="scaleout-docker-e2e-$RUN_ID" MICROVM_ARTIFACT_BUCKET="$BUCKET" MICROVM_BUILD_ROLE_ARN="$BUILD_ROLE" \
      "$ROOT/scaleout-build-docker-session/docker/microvm/create-microvm-image.sh" 2>"$ARTIFACTS/image-build.log")
  [[ "$IMAGE_ARN" == arn:* && "$IMAGE_VERSION" != "None" ]] || fail "image ARN/version missing"
  echo "$IMAGE_ARN $IMAGE_VERSION" > "$ARTIFACTS/image.txt"
fi

log "Final deploy with Docker-session function"
(cd "$ROOT/scaleout-build-docker-infra" && npx cdk deploy "$STACK" --require-approval never \
  -c dockerMicrovmImageArn="$IMAGE_ARN" -c dockerMicrovmImageVersion="$IMAGE_VERSION" \
  -c dockerSessionMaximumSeconds="$MAX_SECONDS" >/dev/null)
FUNCTION_ARN=$(aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
  --query "Stacks[0].Outputs[?OutputKey=='DockerSessionFunctionArn'].OutputValue" --output text)
[[ "$FUNCTION_ARN" == arn:* ]] || fail "session function ARN missing"
echo "$FUNCTION_ARN" > "$ARTIFACTS/function-arn.txt"
export SCALEOUT_DOCKER_SESSION_FUNCTION_ARN="$FUNCTION_ARN"

log "DMS-E2E-02: Lambda lifecycle, ingress token, and close"
printf '%s' '{"action":"create"}' > "$WORK/create.json"
aws lambda invoke --function-name "$FUNCTION_ARN" --region "$REGION" \
  --cli-binary-format raw-in-base64-out --payload fileb://"$WORK/create.json" "$WORK/create-out.json" >/dev/null
SESSION_ID=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); assert "errorMessage" not in d,d; print(d["sessionId"])' "$WORK/create-out.json")
MICROVM_ID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["microvmId"])' "$WORK/create-out.json")
TOKEN=""
for _ in $(seq 1 90); do
  python3 - "$SESSION_ID" <<'PY' > "$WORK/refresh.json"
import json,sys
print(json.dumps({"action":"refresh","sessionId":sys.argv[1]}))
PY
  aws lambda invoke --function-name "$FUNCTION_ARN" --region "$REGION" \
    --cli-binary-format raw-in-base64-out --payload fileb://"$WORK/refresh.json" "$WORK/refresh-out.json" >/dev/null
  TOKEN=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(d.get("authToken",""))' "$WORK/refresh-out.json" 2>/dev/null || true)
  ENDPOINT=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(d.get("endpoint",""))' "$WORK/refresh-out.json" 2>/dev/null || true)
  [[ -n "$TOKEN" && -n "$ENDPOINT" ]] && break
  sleep 2
done
[[ -n "$TOKEN" && -n "$ENDPOINT" ]] || fail "session did not return an ingress token"
aws lambda invoke --function-name "$FUNCTION_ARN" --region "$REGION" \
  --cli-binary-format raw-in-base64-out \
  --payload "$(python3 -c 'import json,sys; print(json.dumps({"action":"close","sessionId":sys.argv[1]}))' "$SESSION_ID")" \
  "$WORK/close-out.json" >/dev/null
for _ in $(seq 1 60); do
  state=$(aws lambda-microvms get-microvm --microvm-identifier "$MICROVM_ID" --region "$REGION" \
    --query state --output text 2>/dev/null || true)
  [[ "$state" == "TERMINATED" ]] && break
  sleep 2
done
[[ "$state" == "TERMINATED" ]] || fail "MicroVM did not terminate"

log "DMS-E2E-03/04: Docker CLI and BuildKit through loopback proxy"
mkdir -p "$WORK/docker" "$WORK/docker-config"
printf '{}
' > "$WORK/docker-config/config.json"
export DOCKER_CONFIG="$WORK/docker-config"
cd "$WORK/docker"
printf 'ignored\n' > ignored.txt
printf 'ignored.txt\n' > .dockerignore
printf 'scaleout Docker MicroVM E2E\n' > hello.txt
cat > Dockerfile <<'DOCKER'
FROM public.ecr.aws/docker/library/alpine:3.21 AS build
ARG MESSAGE=buildkit-through-ingress
RUN printf '%s\n' "$MESSAGE" >/message.txt
FROM scratch
COPY --from=build /message.txt /message.txt
COPY hello.txt /hello.txt
DOCKER
proxy_host=$("${CLI[@]}" docker run --wait-seconds 180 -- sh -c 'printf %s "$DOCKER_HOST"')
[[ "$proxy_host" == tcp://127.0.0.1:* ]] || fail "child did not use loopback proxy: $proxy_host"
"${CLI[@]}" docker run --wait-seconds 180 -- docker build -t scaleout-smoke:local . >"$ARTIFACTS/docker-build.log"
"${CLI[@]}" docker run --wait-seconds 180 -- sh -ceu '
  export DOCKER_BUILDKIT=1
  docker build --progress=plain -t scaleout-buildkit:local .
  docker image inspect scaleout-buildkit:local >/dev/null
' >"$ARTIFACTS/buildkit.log" 2>&1

log "DMS-E2E-05: caller-supplied ECR authentication"
aws ecr create-repository --repository-name "$ECR_REPO" --region "$REGION" >/dev/null
export ECR_PASSWORD="$(aws ecr get-login-password --region "$REGION")"
export IMAGE_TAG="$ECR_URI:$RUN_ID"
"${CLI[@]}" docker run --wait-seconds 180 -- sh -ceu '
  printf "%s" "$ECR_PASSWORD" | docker login --username AWS --password-stdin "${ECR_URI%%/*}"
  docker build -t "$IMAGE_TAG" . >/dev/null
  docker push "$IMAGE_TAG"
' >"$ARTIFACTS/ecr-push.log" 2>&1
aws ecr describe-images --repository-name "$ECR_REPO" --region "$REGION" \
  --image-ids imageTag="$RUN_ID" >/dev/null || fail "ECR image missing"

if [[ "$RUN_IAM_ISOLATION" == "true" ]]; then
  log "DMS-E2E-06: caller IAM isolation"
  ROLE="scaleout-docker-e2e-caller-$RUN_ID"
  CREATED_ROLES+=("$ROLE")
  cat > "$WORK/trust.json" <<JSON
{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"$CALLER_ARN"},"Action":"sts:AssumeRole"}]}
JSON
  aws iam create-role --role-name "$ROLE" --assume-role-policy-document file://"$WORK/trust.json" >/dev/null
  cat > "$WORK/caller-policy.json" <<JSON
{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"$FUNCTION_ARN"}]}
JSON
  aws iam put-role-policy --role-name "$ROLE" --policy-name test --policy-document file://"$WORK/caller-policy.json"
  if aws sts assume-role --role-arn "arn:aws:iam::$ACCOUNT:role/$ROLE" \
      --role-session-name e2e > "$WORK/assume.json" 2>/dev/null; then
    export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN
    read -r AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN < <(
      python3 -c 'import json,sys; c=json.load(open(sys.argv[1]))["Credentials"]; print(c["AccessKeyId"],c["SecretAccessKey"],c["SessionToken"])' "$WORK/assume.json")
  else
    # Some developer identities may create a role but not assume it. A temporary user with the
    # same narrow policy is equivalent for this caller-isolation test.
    USER="scaleout-docker-e2e-user-$RUN_ID"
    CREATED_USERS+=("$USER")
    aws iam create-user --user-name "$USER" >/dev/null
    aws iam put-user-policy --user-name "$USER" --policy-name test \
      --policy-document file://"$WORK/caller-policy.json"
    aws iam create-access-key --user-name "$USER" > "$WORK/access-key.json"
    export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY
    unset AWS_SESSION_TOKEN
    read -r AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY < <(
      python3 -c 'import json,sys; c=json.load(open(sys.argv[1]))["AccessKey"]; print(c["AccessKeyId"],c["SecretAccessKey"])' "$WORK/access-key.json")
    sleep 10  # IAM access-key propagation.
  fi
  aws lambda invoke --function-name "$FUNCTION_ARN" --region "$REGION" \
    --cli-binary-format raw-in-base64-out --payload fileb://"$WORK/create.json" "$WORK/caller-create.json" >/dev/null
  caller_session=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["sessionId"])' "$WORK/caller-create.json")
  aws lambda invoke --function-name "$FUNCTION_ARN" --region "$REGION" \
    --cli-binary-format raw-in-base64-out \
    --payload "$(python3 -c 'import json,sys; print(json.dumps({"action":"close","sessionId":sys.argv[1]}))' "$caller_session")" \
    "$WORK/caller-close.json" >/dev/null
  for command in "aws dynamodb scan --table-name scaleout-build-docker-sessions" \
                 "aws s3 ls" "aws secretsmanager list-secrets" \
                 "aws lambda-microvms list-microvms" "aws ecs list-clusters"; do
    if eval "$command --region "$REGION" >/dev/null 2>&1"; then
      fail "caller unexpectedly allowed: $command"
    fi
  done
  "${CLI[@]}" docker run --wait-seconds 180 -- docker build -t scaleout-caller:local . >/dev/null
  restore_credentials
fi

log "DMS-E2E-07: execution role has no data-plane permissions"
EXECUTION_ROLE=$(aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
  --query "Stacks[0].Outputs[?OutputKey=='DockerMicrovmExecutionRoleArn'].OutputValue" --output text)
role_name=${EXECUTION_ROLE##*/}
for policy in $(aws iam list-role-policies --role-name "$role_name" --query PolicyNames --output text); do
  aws iam get-role-policy --role-name "$role_name" --policy-name "$policy" \
    --query PolicyDocument --output json > "$WORK/role-policy.json"
  python3 - "$WORK/role-policy.json" <<'PY'
import json,sys
forbidden = ("s3:", "dynamodb:", "secretsmanager:", "ecs:", "ecr:")
doc = json.dumps(json.load(open(sys.argv[1])))
assert not any(x in doc for x in forbidden), doc
PY
done

if [[ "$RUN_ABANDONMENT" == "true" ]]; then
  log "DMS-E2E-09: abandoned client is bounded by maximum duration"
  (cd "$ROOT/scaleout-build-docker-infra" && npx cdk deploy "$STACK" --require-approval never \
    -c dockerMicrovmImageArn="$IMAGE_ARN" -c dockerMicrovmImageVersion="$IMAGE_VERSION" \
    -c dockerSessionMaximumSeconds=120 >/dev/null)
  aws lambda invoke --function-name "$FUNCTION_ARN" --region "$REGION" \
    --cli-binary-format raw-in-base64-out --payload fileb://"$WORK/create.json" "$WORK/abandoned.json" >/dev/null
  abandoned=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["microvmId"])' "$WORK/abandoned.json")
  for _ in $(seq 1 80); do
    state=$(aws lambda-microvms get-microvm --microvm-identifier "$abandoned" --region "$REGION" \
      --query state --output text 2>/dev/null || true)
    [[ "$state" == "TERMINATED" ]] && break
    sleep 5
  done
  [[ "$state" == "TERMINATED" ]] || fail "abandoned MicroVM exceeded maximum duration"
fi

log "DMS-E2E-11: Maven docker-build goal"
cd "$ROOT"
mvn -B -q -pl scaleout-build-maven-plugin -am install -DskipTests
mkdir -p "$WORK/maven"
cp "$WORK/docker/Dockerfile" "$WORK/docker/hello.txt" "$WORK/maven/"
cat > "$WORK/maven/pom.xml" <<XML
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>e2e</groupId><artifactId>docker-maven</artifactId><version>1</version>
  <build><plugins><plugin>
    <groupId>cloud.plasticity</groupId><artifactId>scaleout-build-maven-plugin</artifactId><version>1.0.1</version>
    <executions><execution><goals><goal>docker-build</goal></goals></execution></executions>
    <configuration>
      <functionArn>$FUNCTION_ARN</functionArn><region>$REGION</region>
      <tags><tag>scaleout-maven-e2e:local</tag></tags>
    </configuration>
  </plugin></plugins></build>
</project>
XML
mvn -B -q -f "$WORK/maven/pom.xml" package >"$ARTIFACTS/maven-docker-build.log" 2>&1 || fail "Maven docker-build"

log "All automated deployed-AWS checks passed"
