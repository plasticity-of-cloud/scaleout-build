# Authenticated Docker control plane and lease SPI

## Status

This document defines the community foundation for durable Docker MicroVM leases. It replaces the
current direct `LambdaClient.invoke` control plane with a Quarkus HTTP control plane behind an
`AWS_IAM` Lambda Function URL. It does not change the Docker data path: `DockerLocalProxy` and the
in-guest WebSocket bridge remain the compatibility transport until the deployed protocol experiment
has completed.

## Deployment choice

Use the existing Quarkus plus Lambda Web Adapter deployment model.

AWS Lambda Web Functions are not suitable for this control plane today. They do not support the
Java/Quarkus runtime used here, have limited regional availability, remove HTTP `Connection` and
`Upgrade` headers, and do not document an application-visible equivalent of the Function URL request
context that provides the verified caller ARN. A Docker endpoint must preserve its current bridge
until a dedicated deployed test demonstrates that a smaller direct tunnel works for ordinary Docker
operations, `docker exec`, attach, BuildKit, and `docker build`.

## Authentication and identity

1. The client sends HTTP requests to the Function URL and signs every request with SigV4 using
   `SigV4Signer`.
2. The Function URL uses `AWS_IAM` authorization.
3. Lambda validates the signature and Lambda Web Adapter forwards the trusted request context in
   `x-amzn-request-context`.
4. The Quarkus request filter resolves the caller with the existing `CallerIdentityResolver`.
5. The service derives `DockerLeaseSubject` from the verified identity. Request input never contains
   an owner, role, organization, or principal ARN.

Health endpoints are the only unauthenticated routes. Missing or malformed request context returns
401 before any lease code runs.

## SPI

`cloud.plasticity:scaleout-build-docker-session-spi` is intentionally free of Quarkus, AWS SDK,
CDI, persistence, or Marketplace dependencies. It publishes:

- `DockerLeaseSubject`, the server-derived authorization subject;
- `DockerLeaseState` and `DockerLease`, the durable state vocabulary;
- `DockerLeaseLimits`, which enforces the 60-second idle minimum and eight-hour absolute maximum;
- `DockerLeasePolicy`, the policy seam used by community defaults and Pro CDI alternatives;
- `DefaultDockerLeasePolicy`, which allows only `default`, applies a one-minute retention, and
  permits resume only for the lease owner.

`cloud.plasticity:scaleout-build-docker-session-runtime` contains the policy-driven MicroVM lease
lifecycle. It is framework-neutral: a control plane supplies verified `DockerLeaseSubject` values, a
`DockerLeasePolicy`, and a `DockerLeaseStore`. Both the community and Pro Quarkus control planes use
this runtime rather than copying lifecycle code.

`DockerLeaseStore` is a deliberately narrow Community SPI. It reads, creates, and versionally replaces
only the generic `DockerLease` lifecycle record. The runtime ships `DynamoDbDockerLeaseStore` as the
Community default. A Pro deployment can provide its own implementation to atomically reserve capacity
and retain its own records, but the Community contract does not contain Pro fields or rules. Organization
mapping, entitlements, named-lease authorization, quota indexes, audit data, metering, and retention
policy remain Pro concerns. The default record persists `createdAt` and the verified lease subject so a
durable resume decision receives the original lease state rather than reconstructed placeholder data.

The Pro deployment replaces the default policy and store through CDI at priority 100. It must not fork
the transport or allow the client to select a policy.

## HTTP API migration

The new control plane exposes explicit operations rather than accepting an untyped `action` map:

| Method | Path | Operation |
|---|---|---|
| `POST` | `/docker-leases` | Create an implicit or authorized named lease |
| `GET` | `/docker-leases/{id}` | Read an owned lease without token material |
| `POST` | `/docker-leases/{id}/resume` | Authorize resume and mint a fresh ingress token |
| `POST` | `/docker-leases/{id}/token` | Mint a short-lived ingress token for a running lease |
| `DELETE` | `/docker-leases/{id}` | Idempotently terminate an owned lease |

The client migration is additive during one community release: clients accept a Function URL
endpoint and use SigV4 HTTP. The old direct invocation endpoint remains available only for the
existing ephemeral session feature, and is deprecated. It cannot implement durable lease ownership
because direct `InvokeFunction` does not expose the caller identity to application code.

## Transport constraint

Do not state that Lambda MicroVM removes arbitrary Docker upgrade headers. That claim is not
substantiated by the MicroVM documentation. Docker still uses HTTP hijacking for several operations;
the bridge remains until an integration experiment proves an alternative works. The control-plane
HTTP request path is separate from the MicroVM data path.

## Required tests

- unsigned Function URL requests are rejected;
- caller and organization always derive from request context, not input;
- named lease denial in the community default;
- stale or duplicate create, resume, and close requests are idempotent;
- expired leases cannot resume;
- every state transition uses a DynamoDB conditional expression;
- no response, log, or durable DynamoDB item contains an ingress token.
