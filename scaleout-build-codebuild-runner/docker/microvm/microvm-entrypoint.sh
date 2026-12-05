#!/usr/bin/env bash
# Lambda MicroVM entrypoint: start dockerd, then the runner's hook server.
#
# The /run hook is expected to return quickly and let the job run asynchronously. dockerd is
# started here (rather than per job) so a job's first docker command does not race daemon startup.
# Set SCALEOUT_RUNNER_START_DOCKERD=false if a runtime-managed daemon is introduced later.
set -uo pipefail

RUNNER_JAR="${SCALEOUT_RUNNER_JAR:-/opt/scaleout-codebuild/runner.jar}"
HOOK_PORT="${SCALEOUT_RUNNER_HOOK_PORT:-9000}"
WORKER_MAIN="ai.codriverlabs.scaleoutbuild.codebuild.worker.WorkerMain"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"

if [[ "${SCALEOUT_RUNNER_START_DOCKERD:-true}" == "true" ]]; then
    mkdir -p /var/lib/docker /var/run/docker /workspace
    echo "starting dockerd"
    nohup dockerd \
        --host=unix:///var/run/docker.sock \
        --host=tcp://0.0.0.0:8080 \
        --storage-driver=overlay2 \
        --log-level=warn \
        > /var/log/scaleout-codebuild-dockerd.log 2>&1 &
    dockerd_pid=$!

    ready=false
    for _ in $(seq 1 120); do
        if ! kill -0 "$dockerd_pid" 2>/dev/null; then
            echo "dockerd exited during startup; last log lines:" >&2
            tail -50 /var/log/scaleout-codebuild-dockerd.log >&2 || true
            break
        fi
        if docker info >/dev/null 2>&1; then
            ready=true
            break
        fi
        sleep 0.5
    done
    if [[ "$ready" == "true" ]]; then
        echo "dockerd is ready"
    else
        echo "dockerd did not become ready; hook server will still start so /run can report it" >&2
    fi
fi

# hook-server is the runner's MicroVM mode: /ready, /validate, and /run on HOOK_PORT.
# -cp rather than -jar: the shaded jar's manifest entry point is the CLI, while the worker is its
# own main class.
# shellcheck disable=SC2086 -- JAVA_OPTS is intentionally word-split into JVM flags.
exec "$JAVA_BIN" ${JAVA_OPTS:-} -cp "$RUNNER_JAR" "$WORKER_MAIN" --hook-server --port "$HOOK_PORT"