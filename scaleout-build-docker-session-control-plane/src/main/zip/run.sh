#!/bin/bash
# Copyright © 2026 Plasticity.Cloud. All rights reserved.
#
# Lambda Web Adapter starts this HTTP server after it initializes the Lambda Runtime API bridge.
# The runner name is Maven-filtered from project.build.finalName so the launcher and package cannot drift.
set -euo pipefail

exec java \
  -XX:+UseSerialGC \
  -XX:TieredStopAtLevel=1 \
  -Dquarkus.http.port="${PORT:-8080}" \
  -jar "/var/task/${project.build.finalName}-runner.jar"
