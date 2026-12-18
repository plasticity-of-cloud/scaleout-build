# Lambda MicroVM image for Docker-capable CodeBuild-compatible runner jobs.
#
# This Dockerfile is the code-artifact Dockerfile for CreateMicrovmImage. The managed AL2023
# MicroVM base image is supplied separately with --base-image-arn; FROM here supplies the
# application layer (JDK, Docker daemon/CLI, runner jar).
#
# The image MUST be created with additionalOsCapabilities=["ALL"]; dockerd needs to create
# namespaces and mounts inside the MicroVM. See create-microvm-image.sh and README.md.
#
# The image defaults to ARM64 unless MICROVM_CPU_ARCHITECTURE=X86_64 is selected. x86-64
# requires a managed base image version that supports it (version 3 or later).

FROM public.ecr.aws/amazoncorretto/amazoncorretto:25

RUN if command -v dnf >/dev/null 2>&1; then \
        dnf install -y bash git tar gzip unzip findutils which shadow-utils ca-certificates \
            docker iptables procps-ng curl \
        && dnf clean all; \
    else \
        yum install -y bash git tar gzip unzip findutils which shadow-utils ca-certificates \
            docker iptables procps-ng curl \
        && yum clean all; \
    fi

# AWS CLI v2 is used by Docker buildspecs for ECR login (aws ecr get-login-password). The runner
# itself uses the AWS SDK; this is for compatibility with buildspec commands.
RUN set -eux; \
    arch="$(uname -m)"; \
    case "$arch" in \
        aarch64|arm64) cli_arch="aarch64" ;; \
        x86_64|amd64) cli_arch="x86_64" ;; \
        *) echo "unsupported architecture: $arch" >&2; exit 1 ;; \
    esac; \
    curl -fsSL "https://awscli.amazonaws.com/awscli-exe-linux-${cli_arch}.zip" -o /tmp/awscliv2.zip; \
    unzip -q /tmp/awscliv2.zip -d /tmp; \
    /tmp/aws/install; \
    rm -rf /tmp/awscliv2.zip /tmp/aws

RUN mkdir -p /opt/scaleout-codebuild /workspace /var/lib/docker /var/run/docker

COPY target/scaleout-build-codebuild-runner.jar /opt/scaleout-codebuild/runner.jar
COPY docker/microvm/microvm-entrypoint.sh /opt/scaleout-codebuild/microvm-entrypoint.sh
RUN chmod 0755 /opt/scaleout-codebuild/microvm-entrypoint.sh

WORKDIR /workspace

# The MicroVM platform calls /ready and /run on this port. It must match the Hooks.port used by
# create-microvm-image.sh (9000). Docker API traffic from the local Scaleout proxy uses 8080.
EXPOSE 9000 8080

ENTRYPOINT ["/opt/scaleout-codebuild/microvm-entrypoint.sh"]