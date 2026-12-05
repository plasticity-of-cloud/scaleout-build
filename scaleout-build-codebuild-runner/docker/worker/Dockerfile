# Fargate worker image for the CodeBuild-compatible runner.
#
# Build context is the runner module root, because the runner jar and this Dockerfile are both
# produced from that module:
#
#   mvn -DskipTests package
#   docker build -f docker/worker/Dockerfile -t scaleout-codebuild-runner .
#
# The CDK stack uses this same Dockerfile through an ECR asset, so the image is built from the
# same directory layout the local command above uses. There is deliberately no dockerd: Docker
# jobs run on Lambda MicroVM, not on Fargate.

FROM public.ecr.aws/amazoncorretto/amazoncorretto:25

# bash/git/JDK are the toolchain contract for supported buildspecs. runtime-versions is rejected
# by the compiler, so anything a project needs beyond this must be added to this image.
RUN if command -v dnf >/dev/null 2>&1; then \
        dnf install -y bash git tar gzip unzip findutils which shadow-utils ca-certificates \
        && dnf clean all; \
    else \
        yum install -y bash git tar gzip unzip findutils which shadow-utils ca-certificates \
        && yum clean all; \
    fi

RUN mkdir -p /opt/scaleout-codebuild /workspace

COPY target/scaleout-build-codebuild-runner.jar /opt/scaleout-codebuild/runner.jar
COPY docker/worker/entrypoint.sh /opt/scaleout-codebuild/entrypoint.sh
RUN chmod 0755 /opt/scaleout-codebuild/entrypoint.sh

WORKDIR /workspace

# The entrypoint understands the runner's worker mode; extra arguments are appended to it. ECS
# passes the per-job plan through environment variables, so no command override is needed.
ENTRYPOINT ["/opt/scaleout-codebuild/entrypoint.sh"]
CMD ["worker"]