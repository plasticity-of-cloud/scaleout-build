# Application layer for the Docker-session Lambda MicroVM image.
#
# CreateMicrovmImage supplies the managed AL2023 MicroVM base image separately. This Dockerfile
# supplies only the Docker daemon/CLI, JDK, and the lifecycle-hook server. The image is built with
# additionalOsCapabilities=["ALL"] because dockerd requires mounts, namespaces, and overlayfs.
FROM public.ecr.aws/amazoncorretto/amazoncorretto:25

RUN if command -v dnf >/dev/null 2>&1; then \
        dnf install -y bash ca-certificates docker iptables procps-ng && dnf clean all; \
    else \
        yum install -y bash ca-certificates docker iptables procps-ng && yum clean all; \
    fi

RUN mkdir -p /opt/scaleout-docker /var/lib/docker /var/run/docker
COPY target/docker-session.jar /opt/scaleout-docker/docker-session.jar
COPY docker/microvm/entrypoint.sh /opt/scaleout-docker/entrypoint.sh
RUN chmod 0755 /opt/scaleout-docker/entrypoint.sh

EXPOSE 8080 9000
ENTRYPOINT ["/opt/scaleout-docker/entrypoint.sh"]
