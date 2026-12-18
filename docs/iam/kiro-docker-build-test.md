# Kiro Web/Cloud IAM for the remote Docker build test

**Scope: run `docker build` against an already-deployed runner stack.** This is deliberately not a
CDK-deployment policy. Deploying the VPC, ECS service, NLB, IAM roles, Lambda functions, DynamoDB
tables, and S3 bucket belongs to a separate, privileged deployment role. A Kiro test session does
not need any of those permissions.

## Minimal IAM

The local-proxy design has no public Docker endpoint. The standalone `scaleout` CLI invokes the
IAM-authorized `DockerSessionFunction` to start a dedicated MicroVM, then connects directly to that
MicroVM's HTTPS ingress. The only AWS permission the caller needs is
`lambda:InvokeFunction` on that one function.

Attach [`kiro-docker-build-test-policy.json`](kiro-docker-build-test-policy.json), replacing the
placeholder with the exact ARN from the stack's `DockerSessionFunctionArn` output:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "InvokeDockerSessionFunction",
      "Effect": "Allow",
      "Action": "lambda:InvokeFunction",
      "Resource": "arn:aws:lambda:REGION:ACCOUNT_ID:function:scaleout-codebuild-runner-docker-session"
    }
  ]
}
```

There is no Secrets Manager permission, no ECR permission, and no EC2/ECS/DynamoDB/S3 permission in
the test role. The session function's own role starts the MicroVM and mints its short-lived,
port-scoped ingress token. The Docker build traffic never passes through Lambda.

Session IDs are random bearer capabilities for the short-lived session. Grant `lambda:InvokeFunction`
only to trusted test principals, and do not log the session ID or token.

## Network and runtime requirements

The Kiro session needs:

- outbound TCP 443 to the Lambda API endpoint in the stack's region;
- outbound TCP 443 to the MicroVM endpoint (`*.lambda-microvm.<region>.on.aws`);
- the `scaleout` CLI and a Docker CLI. No Maven and no local Docker daemon are required.

The MicroVM pulls base images and pushes images, so the Kiro session does not need registry network
access for the build itself. A registry push still needs registry credentials. For ECR, the
identity obtaining the Docker login token needs `ecr:GetAuthorizationToken`; that is deliberately
not included in this build-only policy.

## Smoke test

```bash
export SCALEOUT_DOCKER_SESSION_FUNCTION_ARN='<DockerSessionFunctionArn output>'

mkdir -p /tmp/scaleout-docker-smoke
printf 'FROM scratch\nCOPY hello.txt /hello.txt\n' \
  > /tmp/scaleout-docker-smoke/Dockerfile
printf 'scaleout docker gateway smoke test\n' \
  > /tmp/scaleout-docker-smoke/hello.txt

cd /tmp/scaleout-docker-smoke
scaleout docker run -- docker build -t scaleout-smoke:local .
scaleout docker run -- docker images scaleout-smoke:local
```

Each `scaleout docker run` creates and closes its own session. To keep one session for a build and
push, run both commands in the same child shell:

```bash
scaleout docker run -- sh -c 'docker build -t app:1.0 . && docker push app:1.0'
```

## Region note

For latency and data-transfer cost, deploy the runner stack in the same region as the Kiro session
where possible. Earlier measurements in this repository found Kiro cloud sessions running in
`us-east-1`; verify the current behavior of your Kiro environment rather than treating that as a
permanent service guarantee.
