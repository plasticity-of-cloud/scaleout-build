#!/usr/bin/env bash
# Verify the standalone Docker MicroVM stack without creating AWS resources.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mvn -q -pl scaleout-build-docker-session,scaleout-build-docker-session-control-plane -am package -DskipTests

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
urls = [r['Properties'] for r in resources if r['Type'] == 'AWS::Lambda::Url']
assert len(functions) == 2, f'expected direct-session and typed-control-plane Lambdas, got {len(functions)}'
assert len(tables) == 1, f'expected exactly one sessions table, got {len(tables)}'
assert len(urls) == 1, f'expected exactly one authenticated Function URL, got {len(urls)}'
legacy = next((f for f in functions if f['Handler'].endswith('DockerSessionHandler::handleRequest')), None)
control_plane = next((f for f in functions if f['Handler'] == 'run.sh'), None)
assert legacy is not None, 'legacy direct-invocation compatibility Lambda is missing'
assert control_plane is not None, 'Quarkus Docker control-plane Lambda is missing'
assert control_plane['Runtime'] == 'java25'
assert control_plane['Architectures'] == ['arm64']
assert control_plane['Timeout'] == 60
env = control_plane['Environment']['Variables']
assert env['AWS_LAMBDA_EXEC_WRAPPER'] == '/opt/bootstrap'
assert env['READINESS_CHECK_PATH'] == '/q/health/ready'
assert env['AWS_LWA_INVOKE_MODE'] == 'response_stream'
assert urls[0]['AuthType'] == 'AWS_IAM'
assert urls[0]['InvokeMode'] == 'RESPONSE_STREAM'
print('Docker MicroVM session stack assertions passed.')
PY
