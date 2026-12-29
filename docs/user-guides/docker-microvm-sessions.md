# Remote Docker builds on Lambda MicroVMs

This optional capability gives a Docker CLI a dedicated, short-lived AWS Lambda MicroVM daemon. It
does not require a local Docker daemon, a public Docker endpoint, or any change to the native-build
control plane.

Choose the guide for your role:

- **[PlatformOps: deployment and operations](platformops/docker-microvm-sessions.md)** — image
  lifecycle, CDK deployment, IAM boundaries, networking, monitoring, upgrades, cleanup, and
  troubleshooting.
- **[End user: remote Docker builds](end-users/docker-microvm-sessions.md)** — prerequisites, CLI
  configuration, `docker build`/`docker push`, Maven goals, registry authentication, and day-to-day
  troubleshooting.

## How it works

A caller invokes an IAM-protected session Lambda to create a MicroVM and obtain a short-lived,
port-scoped ingress token. The local `scaleout` proxy connects to that MicroVM over an authenticated
WebSocket; a small in-guest bridge writes the bytes to dockerd's Unix socket. Docker API and BuildKit
traffic therefore stays between the caller and the MicroVM and never passes through Lambda.

The WebSocket detail matters: Lambda MicroVM ingress does not forward arbitrary HTTP/1.1 `Upgrade`
headers, which Docker uses for exec, attach, and BuildKit sessions. A WebSocket preserves those
byte streams end to end.

The capability has two independently deployable modules:

- `scaleout-build-docker-session`: the session Lambda, in-guest WebSocket bridge, MicroVM lifecycle
  hooks, and image-build tooling.
- `scaleout-build-docker-infra`: a standalone CDK stack. It is not part of the native-build control
  plane stack and is deployed only by operators who opt in.

See [the deployed-AWS test coverage plan](../../design/microvm/docker-support/e2e-test-coverage/README.md)
for the qualification suite and automation entry points.
