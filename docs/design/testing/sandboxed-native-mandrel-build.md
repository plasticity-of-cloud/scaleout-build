# Running the native Mandrel build in a restricted sandbox

Status: verified 2026-12-07 in the Kiro Web sandbox (Linux 6.1, gVisor, Amazon Linux 2023 host tooling).

This is the runbook used to run the same native control-plane build that CI runs, in an environment
that has no usable Docker daemon, a read-only root filesystem, no local GraalVM/Mandrel toolchain,
and no writable `/root/.m2`.

It exists because the failure modes below are all environmental, and several of them look like
product defects until you know what the sandbox is doing. If you are on an ordinary Linux host with
Docker and Java 25, ignore this document and run:

```bash
./build-local.sh --function native
```

---

## 1. What was actually verified

The native build is the one defined by `scaleout-build-control-plane/pom.xml`:

```xml
<quarkus.native.builder-image>quay.io/quarkus/ubi-quarkus-mandrel-builder-image:jdk-25</quarkus.native.builder-image>
<quarkus.native.container-build>true</quarkus.native.container-build>
```

So `./build-local.sh --function native` is equivalent to:

```bash
mvn -B -Pnative -pl scaleout-build-control-plane -am package -DskipTests
```

That command was run inside the sandbox against a private Docker daemon and succeeded:

- builder image: `quay.io/quarkus/ubi-quarkus-mandrel-builder-image:jdk-25` (Mandrel, JDK 25)
- duration: 2m32s
- output: `scaleout-build-control-plane/target/function-native.zip`
- native image: 85.66MB, 81.20MB on disk, x86-64
- `0 downcalls and 0 upcalls registered for foreign access`
- 4 native libraries: `dl`, `pthread`, `rt`, `z`
- no `zstd-jni` on the native-image classpath

The `zstd-jni`/FFM concern does not apply to this image. The jar is present in the local Maven
repository only because Maven build plugins pull it, not because any module has it on its runtime
classpath.

CI independently verified the same build on arm64 (`build-native-function`), so both architectures
were exercised.

---

## 2. Why a private Docker daemon was necessary

Every apparent "Docker is broken" symptom had a sandbox cause:

| Symptom | Cause |
|---|---|
| `docker` runs podman and fails with `could not find a working conmon binary` | `/usr/local/bin/docker` is a symlink to podman; `conmon` is not installed and the root filesystem is read-only, so it cannot be installed with `dnf` |
| `/usr/bin/docker` cannot connect to `unix:///var/run/docker.sock` | the socket is a dummy character device (`1,3`, i.e. `/dev/null`); no daemon is running |
| Maven cannot create `/root/.m2/repository` | root filesystem is read-only |
| `dnf install conmon` fails writing `/var/log/dnf.log` | root filesystem is read-only |
| background `dockerd` disappears between commands, and `/tmp` is empty again | the sandbox reaps background processes and resets `/tmp` per command |
| containerd shim fails with `mkdir /run/containerd/s: read-only file system` | containerd's shim socket directory is under read-only `/run` |
| runc fails with `mkdir /sys/fs/cgroup/docker: read-only file system` | the cgroup filesystem is read-only |
| Docker bridge exists but host-to-container traffic is dropped | gVisor does not carry veth/bridge traffic in this sandbox |

The workaround is a private `dockerd` + external `containerd`, with all state under the workspace,
started and stopped inside the same command as the work that needs it. No system service is
installed and nothing outside the workspace is modified permanently (the one exception is a tmpfs
mount over `/run/containerd`, which lives only for that command's mount namespace).

---

## 3. Storage driver: `vfs`, not overlay2

The private daemon used **`--storage-driver=vfs`**. This was a deliberate conservative choice, not a
measurement that overlay2 is unsupported. It trades efficiency for robustness in an environment
where overlay mounts may be restricted.

What that means in practice:

- `vfs` does **not** provide copy-on-write. Every image layer is a full directory copy.
- The image store grew to **8.9 GB** (`/projects/sandbox/.docker/data/vfs`) for the Mandrel builder
  image plus the small images used while diagnosing container startup. The Maven cache was another
  **449 MB**.
- It does **not** slow down the native compile itself. Quarkus bind-mounts the module's
  `target/*-native-image-source-jar` directory into the builder container, so `native-image` reads
  and writes on the workspace filesystem, not on a vfs layer.
- `overlay2` (or `fuse-overlayfs`) would likely use less disk and start containers faster if the
  sandbox permits it. It was not benchmarked in this session. To try it, change both
  `--storage-driver=vfs` and use a fresh `--data-root`; do not reuse a vfs data root with a
  different driver.

---

## 4. Files used

These three files were created outside the repository, under `/projects/sandbox/.sandbox/`.
They are session-specific; adapt the absolute paths if you reuse them elsewhere.

### 4.1 `with-docker.sh`

Starts containerd and dockerd, waits for the socket, exports the environment, runs the command,
and kills both daemons on exit. It must wrap the command in the same process tree because the
sandbox reaps background processes and wipes `/tmp` between commands.

```bash
#!/usr/bin/env bash
set -uo pipefail

DOCKER_ROOT=/projects/sandbox/.docker
mkdir -p "$DOCKER_ROOT/data" "$DOCKER_ROOT/exec" "$DOCKER_ROOT/containerd" "$DOCKER_ROOT/containerd-state"
SOCK="$DOCKER_ROOT/docker.sock"
CONTAINERD_SOCK="$DOCKER_ROOT/containerd.sock"
rm -f "$SOCK" "$CONTAINERD_SOCK" "$DOCKER_ROOT/dockerd.pid"

# The containerd runc shim insists on /run/containerd for its socket directory,
# which is on the read-only root filesystem here.
if [[ ! -w /run/containerd ]]; then
  mount -t tmpfs tmpfs /run/containerd 2>/dev/null || true
fi
mkdir -p /run/containerd/s 2>/dev/null || true

containerd --config /projects/sandbox/.sandbox/containerd-config.toml \
  >"$DOCKER_ROOT/containerd.log" 2>&1 &
CPID=$!

dockerd \
  --data-root="$DOCKER_ROOT/data" \
  --exec-root="$DOCKER_ROOT/exec" \
  --pidfile="$DOCKER_ROOT/dockerd.pid" \
  --containerd="$CONTAINERD_SOCK" \
  -H "unix://$SOCK" \
  ${DOCKERD_NET_FLAGS:---iptables=false} --storage-driver=vfs \
  --add-runtime crun-nocgroup=/projects/sandbox/.sandbox/crun-nocgroup \
  --default-runtime crun-nocgroup \
  >"$DOCKER_ROOT/dockerd.log" 2>&1 &
DPID=$!
trap 'kill "$DPID" "$CPID" 2>/dev/null || true' EXIT

for _ in $(seq 1 60); do
  [[ -S "$SOCK" ]] && break
  sleep 1
done
[[ -S "$SOCK" ]] || { echo "dockerd failed to create $SOCK" >&2; tail -20 "$DOCKER_ROOT/dockerd.log" >&2; exit 1; }

export DOCKER_HOST="unix://$SOCK"
export TESTCONTAINERS_RYUK_DISABLED=true
export PATH="/usr/bin:$PATH"

"$@"
```

`PATH=/usr/bin:$PATH` matters: it puts the real Docker CLI (`/usr/bin/docker`) ahead of the
`/usr/local/bin/docker` podman symlink.

### 4.2 `containerd-config.toml`

An external containerd is used because its default state directory, `/run/containerd`, is not
writable. `version = 2` is intentional: containerd 2.3.5 migrates it on load, which was verified
with `containerd config dump`.

```toml
version = 2

root = "/projects/sandbox/.docker/containerd"
state = "/projects/sandbox/.docker/containerd-state"

[grpc]
  address = "/projects/sandbox/.docker/containerd.sock"

[plugins."io.containerd.grpc.v1.cri"]
  # Not used by dockerd, but keep the plugin from trying to own /run.
  stream_server_address = "127.0.0.1"
```

### 4.3 `crun-nocgroup`

`runc` cannot create `/sys/fs/cgroup/docker` in this sandbox. `crun` supports a `disabled` cgroup
manager, so a tiny wrapper is registered as Docker's default runtime:

```sh
#!/bin/sh
exec /usr/local/bin/crun --cgroup-manager=disabled "$@"
```

Docker does not allow `--exec-opt native.cgroupdriver=none` ("internally used and cannot be
specified manually"), which is why the runtime wrapper is used instead. Both scripts need
`chmod +x`.

---

## 5. Procedure

### 5.1 Smoke-test container execution

```bash
/projects/sandbox/.sandbox/with-docker.sh docker run --rm busybox:latest echo CONTAINER_OK
```

Expected: `CONTAINER_OK`. This validates the shim socket, cgroup workaround, image pull, and
container start.

### 5.2 Build the native control-plane function

```bash
/projects/sandbox/.sandbox/with-docker.sh \
  mvn -B -Dmaven.repo.local=/projects/sandbox/.m2/repository \
      -Pnative -pl scaleout-build-control-plane -am package -DskipTests
```

`-Dmaven.repo.local` is required because `/root/.m2` cannot be created. Putting the cache under the
workspace also lets it survive between commands.

### 5.3 Verify the artifact

```bash
unzip -l scaleout-build-control-plane/target/function-native.zip
rm -rf /tmp/fn && mkdir /tmp/fn
unzip -q scaleout-build-control-plane/target/function-native.zip -d /tmp/fn
BIN=$(find /tmp/fn -maxdepth 1 -type f ! -name '*.zip' | head -1)
file "$BIN"
test -x "$BIN" && echo executable
```

Do this in the same command if you need `/tmp`; use a workspace directory instead if you need the
extracted files to survive.

### 5.4 Verify the CDK app with exec-maven-plugin

The bumped `exec-maven-plugin` is exercised by running the infra app from its own directory:

```bash
cd scaleout-build-control-plane-infra
mvn -B -Dmaven.repo.local=/projects/sandbox/.m2/repository exec:java
```

Running it from the repository root fails with `CannotFindAsset`, because the app resolves the
function zip relative to its own working directory. From the module directory it succeeds.

### 5.5 Run the reactor tests

The sandbox occupies ports 8080-8082, so Quarkus's test port (8081 by default) must be moved:

```bash
/projects/sandbox/.sandbox/with-docker.sh \
  env QUARKUS_HTTP_TEST_PORT=18081 PORT=18080 \
  mvn -B -Dmaven.repo.local=/projects/sandbox/.m2/repository \
      -Dtest='!S3StagingIntegrationTest,!AgentHookServerTest,!AgentMainDirectS3IoTest,!S3IoTest,!AgentMainTest' \
      -Dsurefire.failIfNoSpecifiedTests=false \
      clean verify
```

That command passes all modules. The exclusions are explained below.

---

## 6. Known sandbox limitations (not product defects)

### 6.1 Four Testcontainers tests cannot run here

`S3StagingIntegrationTest`, `AgentHookServerTest`, `AgentMainDirectS3IoTest`, and `S3IoTest` start
a SeaweedFS container and connect to its mapped host port. In this sandbox the bridge is created
and the container gets an IP, but host-to-veth traffic is dropped and `docker-proxy` resets the
connection. `docker run` itself works, so the native build is unaffected.

These tests need a host with working Docker bridge networking. CI runs them successfully.

### 6.2 `AgentMainTest.passesThePgoInstrumentFlagThrough` is pre-existing flaky here

This test omits `ENV_EXPECTED_ARTIFACTS`, so `ArtifactCollector` falls back to scanning `output/`
and filters by:

```java
Files.getLastModifiedTime(entry).toInstant().isBefore(notModifiedBefore)
```

In this sandbox the filesystem mtime is consistently a few milliseconds **before** `Instant.now()`
even immediately after writing a file, measured on both `/tmp` and the workspace:

| Location | mtime minus `Instant.now()` |
|---|---|
| `/tmp` | -1.9 ms to -11.4 ms |
| `/projects/sandbox` | -2.2 ms to -4.3 ms |

The fake binary is therefore always considered older than the build start and is excluded, so the
test reports `native-image reported success but produced no artifact`. It passed once and failed
once on pristine `main` during this session; it is unrelated to any dependency bump. On normal
Linux the mtime is after `Instant.now()` and the test passes, which is what CI shows.

### 6.3 First CI run hit Maven Central rate limiting

The first `build-and-test` run failed before compiling anything: Maven Central returned HTTP 429
for `software.amazon.awssdk:bom:2.59.16`, `jackson-bom:2.23.0`, and `junit-bom:6.1.3` in the same
resolution. Rerunning the failed job succeeded. This is CI infrastructure noise, not a dependency
problem; all three BOMs resolve normally from a different IP.

---

## 7. Cleanup

The private daemon dies with the wrapping command. The persistent disk use is:

```bash
rm -rf /projects/sandbox/.docker   # 8.9 GB, mostly vfs image layers
rm -rf /projects/sandbox/.m2       # 449 MB Maven cache
```

The scripts under `/projects/sandbox/.sandbox/` can be left in place; they are outside the
repository and are not part of this change.
