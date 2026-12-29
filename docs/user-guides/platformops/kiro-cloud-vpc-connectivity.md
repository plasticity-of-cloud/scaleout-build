# Kiro Cloud sessions, private VPC access, and scaleout-build

This guide is for PlatformOps teams that want a Kiro Web or Kiro Cloud session to reach
scaleout-build resources without making the relevant paths public.

It applies when the code executes in a **Kiro Cloud session** that has a Kiro VPC connection. The
Kiro browser application is not placed in your VPC. Confirm the new session's **VPC connectivity**
card shows the expected connection before relying on this design.

## Short answer

Yes, this works, with three separate network paths:

1. **Kiro Cloud session → Docker session Lambda**: AWS Lambda Invoke API. Use a Lambda interface
   VPC endpoint for a fully private path, or NAT/public AWS endpoints if private-only access is not
   required.
2. **Kiro Cloud session → Docker MicroVM**: the MicroVM's service-managed HTTPS endpoint. Use the
   `com.amazonaws.<region>.lambda-microvm` interface VPC endpoint with private DNS to keep this
   traffic inside AWS PrivateLink.
3. **Docker MicroVM → private build dependencies**: Lambda MicroVM VPC egress connector. Its ENIs
   live in a selected VPC; ordinary VPC routing, including a direct peering route, can reach private
   registries, package mirrors, databases, or internal APIs.

Kiro's feature is a **VPC connection**, not VPC peering. Kiro creates a network interface for each
new cloud sandbox in subnets you select. VPC peering is optional and is your AWS-network topology
for reaching a separate VPC from those subnets.

## Support and regional constraints

At the time this guide was written, Kiro documents VPC connections for Enterprise IAM Identity
Center profiles in **US East (N. Virginia), `us-east-1`**. The VPC connection must be in the same
Region as the Kiro profile. Review [Kiro's current VPC connection requirements](https://kiro.dev/docs/cloud-sessions/vpc/)
before implementation.

For the lowest-latency, private-only Docker path, deploy the Docker MicroVM stack in `us-east-1` as
well. Lambda MicroVM connectivity interface endpoints are regional. A Kiro session can still reach
resources in another Region through public AWS endpoints or a deliberately designed private network,
but that is not the simple PrivateLink topology described here.

## What this does and does not privatize

| Path | Private-only design | Notes |
|---|---|---|
| Kiro session to `DockerSessionFunction` | Lambda interface endpoint: `com.amazonaws.us-east-1.lambda` | The session still needs IAM `lambda:InvokeFunction`. |
| Kiro session to Docker MicroVM endpoint | MicroVM interface endpoint: `com.amazonaws.us-east-1.lambda-microvm` with private DNS | The endpoint policy authorizes `lambda:ConnectMicrovm`; the per-session ingress token remains required. |
| Docker MicroVM to private resources | `VPC_EGRESS` Lambda Network Connector | The connector is bound at `RunMicrovm` time and cannot change on a running VM. |
| Kiro session to native-build control-plane Function URL | NAT, proxy, or another public-egress path | Lambda Function URLs are not reached through the Lambda API interface endpoint. The Docker-session flow does not use the Function URL. |
| Docker MicroVM public registry/package access | NAT or service-managed Elastic IP through its VPC egress connector | Attaching a VPC egress connector replaces default public egress. Plan the VPC's internet route. |

## Recommended private topology

```text
Kiro Web / Kiro Cloud session
  │ ENI in Kiro-connected VPC subnets
  │
  ├─ interface endpoint: com.amazonaws.us-east-1.lambda
  │       └─ InvokeFunction → scaleout-build-docker-session
  │
  └─ interface endpoint: com.amazonaws.us-east-1.lambda-microvm
          └─ private DNS for *.lambda-microvm.us-east-1.on.aws
                  └─ authenticated WebSocket → Docker MicroVM ingress

Docker MicroVM
  │ Lambda VPC egress connector ENIs in the selected workload VPC
  └─ direct VPC route or VPC peering route → private registry / package mirror / internal API
```

The Docker MicroVM ingress does **not** connect directly to a workload VPC address. It connects to
the service-managed MicroVM endpoint through PrivateLink. The VPC egress connector is for traffic
originating inside the MicroVM.

## Prerequisites

### Kiro profile

- Enterprise plan, IAM Identity Center profile, and Kiro Controls enabled.
- Profile and VPC in `us-east-1`.
- Kiro administrator permissions listed in the
  [Kiro VPC connection documentation](https://kiro.dev/docs/cloud-sessions/vpc/), including the
  `q:*VpcConnection` actions, `q:DiscoverVpc`, and constrained `iam:PassRole` to
  `q.amazonaws.com`.
- One to 20 suitable subnets and one to five **non-default** security groups.
- Non-overlapping VPC CIDRs. Kiro reserves `100.124.0.0/16`, `172.17.0.0/16`, and
  `169.254.0.0/16`; your Kiro-connected VPC cannot overlap them.

Use dedicated private subnets and a dedicated Kiro-session security group. Each running Kiro sandbox
consumes a subnet address.

### scaleout-build deployment

- `ScaleoutBuildDockerMicroVm` deployed in the target Region with a current Docker MicroVM image.
- The Docker session Lambda function ARN, for example
  `arn:aws:lambda:us-east-1:111122223333:function:scaleout-build-docker-session`.
- If the Docker MicroVM must reach private services, an active `VPC_EGRESS` Lambda Network
  Connector. Configure it as `dockerMicrovmVpcEgressConnectorArn` when deploying the Docker stack.
- If Kiro and scaleout-build use different AWS accounts, a cross-account IAM decision for Lambda
  invocation, documented below.

## Step 1: connect Kiro Cloud sessions to a VPC

Follow Kiro's [Connect cloud sessions to your VPC](https://kiro.dev/docs/cloud-sessions/vpc/)
workflow:

1. In the Kiro console, open **Settings → VPC connectivity → Manage VPC connections**.
2. Create a VPC connection with the dedicated private subnets and Kiro-session security group.
3. Choose or create the Kiro service role. For a VPC in a separate account, use Kiro's documented
   service-role-to-VPC-role trust chain instead of broad cross-account policies.
4. Set the connection as the profile's **Default VPC connection** in Controls.
5. Publish the Controls change.
6. Start a **new** Kiro Cloud session. Existing sessions do not move to the connection.
7. Confirm the VPC connection name, VPC ID, and Region in the session UI or CLI session details.

Kiro creates and removes an ENI for each connected sandbox. Do not allow destination access by
individual sandbox IP. Allow the Kiro session security group instead.

## Step 2: create interface endpoints in the Kiro-connected VPC

Create these interface endpoints in the same VPC and in subnets reachable by Kiro session ENIs.
Enable private DNS on both.

| AWS service | Endpoint service name | Why |
|---|---|---|
| Lambda API | `com.amazonaws.us-east-1.lambda` | Kiro invokes the Docker session Lambda. |
| Lambda MicroVM connectivity | `com.amazonaws.us-east-1.lambda-microvm` | The local proxy opens an authenticated WebSocket to a running MicroVM. |

Example:

```bash
export AWS_REGION=us-east-1
export KIRO_VPC_ID=vpc-0123456789abcdef0
export KIRO_SUBNET_IDS='subnet-aaa subnet-bbb'
export KIRO_SESSION_SG=sg-kiro-session
export VPCE_SG=sg-lambda-endpoints

aws ec2 create-vpc-endpoint \
  --vpc-id "$KIRO_VPC_ID" \
  --vpc-endpoint-type Interface \
  --service-name "com.amazonaws.${AWS_REGION}.lambda" \
  --subnet-ids $KIRO_SUBNET_IDS \
  --security-group-ids "$VPCE_SG" \
  --private-dns-enabled

aws ec2 create-vpc-endpoint \
  --vpc-id "$KIRO_VPC_ID" \
  --vpc-endpoint-type Interface \
  --service-name "com.amazonaws.${AWS_REGION}.lambda-microvm" \
  --subnet-ids $KIRO_SUBNET_IDS \
  --security-group-ids "$VPCE_SG" \
  --private-dns-enabled
```

With private DNS enabled, ordinary MicroVM endpoint names such as
`<id>.lambda-microvm.us-east-1.on.aws` resolve to the endpoint ENIs inside this VPC. The CLI and
proxy need no special hostname or TLS override.

### Endpoint security groups

Configure:

- Kiro session security group: outbound TCP 443 to the endpoint security group.
- Endpoint security group: inbound TCP 443 from the Kiro session security group.
- Keep endpoint security-group egress at least sufficient for response traffic. Security groups are
  stateful.

Do not open endpoint ingress to `0.0.0.0/0` just to make this work.

### MicroVM endpoint policy

The `lambda-microvm` endpoint policy is special. Connections authenticate with a MicroVM token, not
an IAM principal. AWS evaluates the policy with an anonymous principal, so it must use
`"Principal": "*"` and `"Resource": "*"`. Restrict the scaleout-build account using
`aws:ResourceAccount`:

```json
{
  "Statement": [
    {
      "Effect": "Allow",
      "Principal": "*",
      "Action": "lambda:ConnectMicrovm",
      "Resource": "*",
      "Condition": {
        "StringEquals": {
          "aws:ResourceAccount": "111122223333"
        }
      }
    }
  ]
}
```

Replace `111122223333` with the account that owns the Docker MicroVM. Do not use
`aws:PrincipalArn` or a Kiro role ARN here; requester identity is not available to this endpoint
policy evaluation.

For the Lambda API endpoint, use a normal endpoint policy that permits only the Kiro session role to
invoke the exact session function ARN.

## Step 3: IAM for the Kiro session

Network access does not grant AWS API access. The AWS identity available in the Kiro session needs:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "InvokeScaleoutDockerSession",
      "Effect": "Allow",
      "Action": "lambda:InvokeFunction",
      "Resource": "arn:aws:lambda:us-east-1:111122223333:function:scaleout-build-docker-session"
    }
  ]
}
```

If the Kiro session role and Docker session Lambda are in different accounts:

1. Grant the Kiro session role the identity policy above.
2. Add a Lambda resource-based permission for the trusted external account or organization. Keep the
   identity policy scoped to the exact role/function pair.
3. Restrict the Lambda interface endpoint policy to that role and exact function ARN.
4. Keep the `lambda-microvm` endpoint policy restricted by `aws:ResourceAccount` as described above.

A VPC connection or peering route does not replace these IAM checks.

## Step 4: connect the Docker MicroVM to private services

Use a Lambda Network Connector with `VpcEgressConfiguration` in the workload VPC. The connector
creates managed ENIs in your selected subnets and security groups. Supply its ARN to the Docker
stack:

```bash
cd scaleout-build-docker-infra
npx aws-cdk@2 deploy ScaleoutBuildDockerMicroVm \
  -c dockerMicrovmImageArn="$IMAGE_ARN" \
  -c dockerMicrovmImageVersion="$IMAGE_VERSION" \
  -c dockerMicrovmVpcEgressConnectorArn="$CONNECTOR_ARN"
```

### Existing VPC peering

A connector ENI can reach resources over a **direct** VPC peering connection if all of the following
are true:

- The connector VPC and destination VPC have non-overlapping CIDRs.
- Each relevant route table has a route for the other VPC CIDR through the peering connection.
- Security groups and network ACLs allow the actual ports and protocols.
- DNS resolution works for the target. Associate private hosted zones with the connector VPC or use
  Route 53 Resolver rules where needed.
- The path is not relying on transitive peering. VPC peering is not transitive: `A → B → C` does not
  let A reach C through B.

For a private registry, allow inbound registry port access from the connector security group. For a
private package mirror, allow its HTTPS port. Prefer security-group references over broad CIDRs where
your VPC/account topology supports them.

### Public egress after attaching a connector

A VPC egress connector replaces the MicroVM's default internet egress. If Docker must still pull
public base images or packages, give the connector VPC an internet path:

- private subnets plus a NAT gateway; or
- public connector subnets plus a service-managed Elastic IP configuration, following the Lambda
  MicroVM network connector requirements.

If the Kiro session uses a private VPC connection, it independently needs NAT or VPC endpoints for
its own package/registry/API access.

## Step 5: validate from a Kiro Cloud session

In a new VPC-connected Kiro session:

```bash
export AWS_REGION=us-east-1
export SCALEOUT_DOCKER_SESSION_FUNCTION_ARN='<DockerSessionFunctionArn>'

# Lambda API path: should resolve and invoke through the Lambda interface endpoint.
aws lambda get-function \
  --function-name "$SCALEOUT_DOCKER_SESSION_FUNCTION_ARN" \
  --region "$AWS_REGION" \
  --query 'Configuration.FunctionName' --output text

mkdir -p /tmp/kiro-scaleout-smoke && cd /tmp/kiro-scaleout-smoke
printf 'FROM public.ecr.aws/docker/library/alpine:3.21\nRUN echo private-path-ok\n' > Dockerfile
scaleout docker run -- docker build -t kiro-scaleout-smoke:local .
```

Validate private DNS from inside the Kiro session while a Docker session is active. The hostname
should resolve to RFC1918 addresses assigned to the `lambda-microvm` interface endpoint:

```bash
getent hosts '<microvm-id>.lambda-microvm.us-east-1.on.aws'
```

For an end-to-end private registry test, build and push to the private registry through the connector
VPC route. Run the deployed test workflow described in
[`docker-microvm-e2e.yml`](../../../.github/workflows/docker-microvm-e2e.yml) from an approved
integration account, adapting it for your private registry and connector.

## Troubleshooting

| Symptom | Check |
|---|---|
| Kiro VPC connection cannot be created | Profile plan/region, Controls migration, CIDR overlap, subnet availability zone, non-default security groups, and service role trust. |
| New Kiro session does not show the connection | Default connection was not published, or the session pre-dates the change. Start a new session. |
| Kiro cannot invoke the Docker session Lambda | Kiro session role identity policy, Lambda resource policy for cross-account access, Lambda interface endpoint policy, and endpoint SG rules. |
| Docker session Lambda invokes but proxy cannot reach the MicroVM | `lambda-microvm` endpoint private DNS, endpoint SG inbound 443, endpoint policy with anonymous principal and `lambda:ConnectMicrovm`, valid token, and port 8080. |
| MicroVM cannot reach a private registry | Connector is ACTIVE, attached at run time, route tables include the direct peering path, connector SG egress and registry SG ingress are correct, and private DNS resolves. |
| MicroVM loses public image pulls after VPC connector enabled | Add NAT or service-managed EIPs to the connector VPC; attaching VPC egress replaces default public egress. |
| Function URL native builds cannot stay private | The existing Function URL path needs NAT/proxy/public egress. Docker sessions use Lambda API + MicroVM PrivateLink instead. |

## References

- [Kiro: connect cloud sessions to your VPC](https://kiro.dev/docs/cloud-sessions/vpc/)
- [AWS Lambda MicroVM networking](https://docs.aws.amazon.com/lambda/latest/dg/microvms-networking.html)
- [Remote Docker MicroVM PlatformOps guide](docker-microvm-sessions.md)
- [Remote Docker MicroVM end-user guide](../end-users/docker-microvm-sessions.md)
