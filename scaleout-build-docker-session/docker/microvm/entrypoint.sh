#!/usr/bin/env bash
# Starts dockerd before the MicroVM lifecycle-hook server exposes readiness on port 9000.
set -euo pipefail

mkdir -p /var/lib/docker /var/run/docker
# The TCP listener is reachable only through Lambda MicroVM's authenticated ingress. Lambda
# MicroVMs use overlay2; vfs is available only as a local nested-Docker smoke-test fallback.
storage_driver="${SCALEOUT_DOCKER_STORAGE_DRIVER:-overlay2}"
nohup dockerd \
  --host=unix:///var/run/docker.sock \
  --host=tcp://0.0.0.0:8080 \
  --tls=false \
  --storage-driver="$storage_driver" \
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
exec java -cp /opt/scaleout-docker/docker-session.jar \
  ai.codriverlabs.scaleoutbuild.dockersession.DockerMicrovmHookServer 9000
