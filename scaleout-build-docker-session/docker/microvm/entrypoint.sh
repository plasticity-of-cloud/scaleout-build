#!/usr/bin/env bash
# Starts dockerd and the WebSocket bridge before the MicroVM lifecycle-hook server reports ready.
set -euo pipefail

mkdir -p /var/lib/docker /var/run/docker
# The bridge is the only listener reachable through Lambda MicroVM ingress. Docker's TCP listener
# stays disabled; clients reach dockerd through the authenticated WebSocket-to-Unix-socket bridge.
nohup dockerd \
  --host=unix:///var/run/docker.sock \
  --storage-driver="${SCALEOUT_DOCKER_STORAGE_DRIVER:-overlay2}" \
  --log-level=warn \
  >/var/log/scaleout-dockerd.log 2>&1 &
dockerd_pid=$!

for _ in $(seq 1 120); do
  if ! kill -0 "$dockerd_pid" 2>/dev/null; then
    echo "dockerd exited during startup" >&2
    tail -50 /var/log/scaleout-dockerd.log >&2 || true
    exit 1
  fi
  if docker info >/dev/null 2>&1; then
    break
  fi
  sleep 0.5
done

docker info >/dev/null 2>&1 || { echo "dockerd did not become ready" >&2; exit 1; }

java -cp /opt/scaleout-docker/docker-session.jar \
  cloud.plasticity.scaleoutbuild.dockersession.DockerWebSocketBridge 8080 /var/run/docker.sock &
bridge_pid=$!

for _ in $(seq 1 50); do
  if ! kill -0 "$bridge_pid" 2>/dev/null; then
    echo "Docker WebSocket bridge exited during startup" >&2
    exit 1
  fi
  if (echo > /dev/tcp/127.0.0.1/8080) >/dev/null 2>&1; then
    break
  fi
  sleep 0.2
done

exec java -cp /opt/scaleout-docker/docker-session.jar \
  cloud.plasticity.scaleoutbuild.dockersession.DockerMicrovmHookServer 9000
