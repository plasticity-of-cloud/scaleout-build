#!/usr/bin/env bash
# Entrypoint for the Fargate worker container.
#
# Runtime contract (WorkerMain):
#   - no arguments (the image CMD) -> run one job from SCALEOUT_RUNNER_PLAN_S3_URI;
#   - "worker ..."                 -> run the worker with the supplied WorkerMain arguments;
#   - anything else                -> exec it, which keeps debugging shells possible.
set -euo pipefail

RUNNER_JAR="${SCALEOUT_RUNNER_JAR:-/opt/scaleout-codebuild/runner.jar}"
WORKER_MAIN="ai.codriverlabs.scaleoutbuild.codebuild.worker.WorkerMain"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"

run_worker() {
    if [[ "$#" -eq 0 && -n "${SCALEOUT_RUNNER_PLAN_S3_URI:-}" ]]; then
        set -- --plan-uri "$SCALEOUT_RUNNER_PLAN_S3_URI"
    fi
    # -cp rather than -jar: the shaded jar's manifest entry point is the CLI, while the worker
    # is its own main class.
    # shellcheck disable=SC2086 -- JAVA_OPTS is intentionally word-split into JVM flags.
    exec "$JAVA_BIN" ${JAVA_OPTS:-} -cp "$RUNNER_JAR" "$WORKER_MAIN" "$@"
}

mode="${1:-worker}"
case "$mode" in
    worker)
        if [[ "$#" -gt 0 ]]; then
            shift
        fi
        run_worker "$@"
        ;;
    hook-server)
        # Local convenience only; Fargate does not run the hook server.
        shift || true
        run_worker --hook-server "$@"
        ;;
    *)
        exec "$@"
        ;;
esac