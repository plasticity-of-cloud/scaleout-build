# Kiro Web/Cloud IAM for the remote Docker build test

**Scope: run `docker build` against an already-deployed gateway.** This is deliberately not a
CDK-deployment policy. Deploying the VPC, ECS service, NLB, IAM roles, Lambda, DynamoDB table, and
Secrets Manager secret belongs to a separate, privileged deployment role. A Kiro test session does
not need any of those permissions.

There are two supported credential paths.

## Option A — no AWS permissions in the Kiro session

Inject the gateway token into the Kiro session as a secret environment variable:

```bash
export SCALEOUT_DOCKER_TOKEN='<token-from-the-deployment-secret>'
```

Then `docker-env` does not call Secrets Manager and the session needs **no IAM permissions at all**:

```bash
eval "$(java -jar scaleout-build-codebuild-runner.jar docker-env \
  --gateway "$DOCKER_BUILD_ENDPOINT")"

docker build -t scaleout-smoke:local .
```

This is the preferred path for Kiro Web/Cloud: whoever operates the stack retrieves the token once
and stores it in the session's secret configuration. `docker-env` makes no AWS API call in this
mode. Its output still contains the token inside `DOCKER_HOST`, so capture it with `eval` rather
than printing it to logs.

## Option B — one Secrets Manager permission

If the Kiro session should read the token itself, attach
[`kiro-docker-build-test-policy.json`](kiro-docker-build-test-policy.json), replacing the
placeholders with the exact token-secret ARN from the stack's `DockerBuildTokenSecretArn` output:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ReadDockerGatewayToken",
      "Effect": "Allow",
      "Action": "secretsmanager:GetSecretValue",
      "Resource": "arn:aws:secretsmanager:REGION:ACCOUNT_ID:secret:SECRET_NAME-SUFFIX"
    }
  ]
}
```

That is the entire IAM requirement: one action on one secret. It grants no EC2, ECS, Lambda,
DynamoDB, S3, ECR, IAM, or CloudFormation permissions. The gateway uses its own task role to start
and authenticate to the MicroVM.

Use the secret ARN exactly as CloudFormation reports it; Secrets Manager appends a random suffix to
the secret name.

## Network requirements

The IAM policy is only one half of the requirement. The Kiro session needs:

- outbound TCP 443 to the `DockerBuildEndpoint` hostname (the NLB);
- outbound TCP 443 to `secretsmanager.<region>.amazonaws.com` when using Option B;
- a Docker CLI. No local Docker daemon is required.

The MicroVM pulls base images and pushes images, so the Kiro session does not need registry network
access for the build itself. A registry push still needs registry credentials. For ECR, the
identity obtaining the Docker login token needs `ecr:GetAuthorizationToken`; that is deliberately
not included in this build-only policy.

## Minimal smoke test

From the repository root, after setting up either credential path:

```bash
mkdir -p /tmp/scaleout-docker-smoke
printf 'FROM scratch\nCOPY hello.txt /hello.txt\n' \
  > /tmp/scaleout-docker-smoke/Dockerfile
printf 'scaleout docker gateway smoke test\n' \
  > /tmp/scaleout-docker-smoke/hello.txt

cd /tmp/scaleout-docker-smoke
docker build -t scaleout-smoke:local .
docker images scaleout-smoke:local
```

The build runs entirely in the remote MicroVM; `docker images` uses the same session and confirms
the image remained in that session's daemon. No `docker push` is needed for the smoke test.

## Region note

For latency and data-transfer cost, deploy the gateway in the same region as the Kiro session where
possible. Earlier measurements in this repository found Kiro cloud sessions running in `us-east-1`;
verify the current behavior of your Kiro environment rather than treating that as a permanent
service guarantee.
