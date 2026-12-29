#!/usr/bin/env bash
# Verify the standalone Docker MicroVM session stack without creating AWS resources.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mvn -q -pl scaleout-build-docker-session -am package -DskipTests

cd scaleout-build-docker-infra
npx cdk synth ScaleoutBuildDockerMicroVm --json \
  -c dockerMicrovmImageArn=arn:aws:lambda:eu-west-1:123456789012:microvm-image:scaleout-docker-session \
  -c dockerMicrovmImageVersion=1 > /tmp/scaleout-docker-microvm-synth.json

python3 - <<'PY'
import json

template = json.load(open('/tmp/scaleout-docker-microvm-synth.json'))
resources = template['Resources'].values()
functions = [r['Properties'] for r in resources if r['Type'] == 'AWS::Lambda::Function']
tables = [r['Properties'] for r in resources if r['Type'] == 'AWS::DynamoDB::Table']
assert len(functions) == 1, f'expected exactly one session Lambda, got {len(functions)}'
assert len(tables) == 1, f'expected exactly one sessions table, got {len(tables)}'
function = functions[0]
assert function['Runtime'] == 'java25'
assert function['Architectures'] == ['arm64']
assert function['Handler'].endswith('DockerSessionHandler::handleRequest')
assert function['Timeout'] == 60
assert not [r for r in resources if r['Type'] == 'AWS::Lambda::Url'], 'session Lambda must not have a Function URL'
print('Docker MicroVM session stack assertions passed.')
PY
