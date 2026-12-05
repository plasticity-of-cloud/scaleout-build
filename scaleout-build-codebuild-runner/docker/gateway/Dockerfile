# Streaming Docker Engine API gateway.
#
# The gateway runs as a Fargate service behind a network load balancer. It starts one
# Docker-capable MicroVM per DOCKER_HOST session and relays the build context without buffering it.
# The same shaded jar as the CodeBuild-compatible runner supplies the entry point.

FROM public.ecr.aws/amazoncorretto/amazoncorretto:25

COPY target/scaleout-build-codebuild-runner.jar /opt/scaleout-codebuild/runner.jar

EXPOSE 8080

ENTRYPOINT ["java", "-cp", "/opt/scaleout-codebuild/runner.jar", \
  "ai.codriverlabs.scaleoutbuild.codebuild.gateway.DockerBuildGatewayMain"]