/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.maven;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

/**
 * Runs {@code docker build} with {@code DOCKER_HOST} pointing at a dedicated remote MicroVM.
 *
 * <p>This is the Maven-native convenience path. Projects that already use another Docker Maven
 * plugin can instead bind {@code docker-proxy}/{@code docker-proxy-stop} and point that plugin at
 * {@code ${scaleout.docker.host}}.
 */
@Mojo(name = "docker-build", defaultPhase = org.apache.maven.plugins.annotations.LifecyclePhase.PACKAGE)
public final class DockerBuildMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(property = "scaleout.docker.sessionFunctionArn",
            defaultValue = "${env.SCALEOUT_DOCKER_SESSION_FUNCTION_ARN}")
    private String functionArn;

    @Parameter(property = "scaleout.awsRegion", defaultValue = "${env.AWS_REGION}")
    private String region;

    @Parameter(property = "scaleout.docker.waitSeconds", defaultValue = "120")
    private int waitSeconds;

    @Parameter(property = "docker.command", defaultValue = "docker")
    private String dockerCommand;

    @Parameter(property = "docker.context", defaultValue = "${project.basedir}")
    private File context;

    @Parameter(property = "docker.dockerfile")
    private String dockerfile;

    @Parameter(property = "docker.tags")
    private List<String> tags;

    @Parameter(property = "docker.platform")
    private String platform;

    @Parameter
    private Map<String, String> buildArgs;

    @Override
    public void execute() throws MojoExecutionException {
        String sessionFunctionArn = functionArn;
        if (sessionFunctionArn == null || sessionFunctionArn.isBlank()) {
            sessionFunctionArn = System.getenv("SCALEOUT_DOCKER_SESSION_FUNCTION_ARN");
        }
        if (sessionFunctionArn == null || sessionFunctionArn.isBlank()) {
            throw new MojoExecutionException(
                    "Set scaleout.docker.sessionFunctionArn or SCALEOUT_DOCKER_SESSION_FUNCTION_ARN");
        }
        String key = project.getBasedir().getAbsolutePath();
        DockerProxySupport.Running running =
                DockerProxySupport.start(key, sessionFunctionArn, region(), waitSeconds);
        try {
            List<String> command = new ArrayList<>();
            command.add(dockerCommand);
            command.add("build");
            if (dockerfile != null && !dockerfile.isBlank()) {
                command.add("-f");
                command.add(dockerfile);
            }
            if (platform != null && !platform.isBlank()) {
                command.add("--platform");
                command.add(platform);
            }
            if (tags != null) {
                for (String tag : tags) {
                    if (tag != null && !tag.isBlank()) {
                        command.add("-t");
                        command.add(tag);
                    }
                }
            }
            if (buildArgs != null) {
                for (Map.Entry<String, String> entry : buildArgs.entrySet()) {
                    command.add("--build-arg");
                    command.add(entry.getKey() + "=" + entry.getValue());
                }
            }
            command.add(context.getAbsolutePath());

            ProcessBuilder process = new ProcessBuilder(command);
            process.directory(context);
            process.environment().put("DOCKER_HOST", running.proxy().dockerHost());
            process.environment().remove("DOCKER_TLS_VERIFY");
            process.environment().remove("DOCKER_CERT_PATH");
            process.inheritIO();
            int exit = process.start().waitFor();
            if (exit != 0) {
                throw new MojoExecutionException("docker build failed with exit code " + exit);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("docker build interrupted", e);
        } catch (java.io.IOException e) {
            throw new MojoExecutionException("failed to run docker build: " + e.getMessage(), e);
        } finally {
            DockerProxySupport.stop(key);
        }
    }

    private String region() {
        if (region != null && !region.isBlank()) {
            return region;
        }
        String env = System.getenv("AWS_DEFAULT_REGION");
        return env == null || env.isBlank() ? "us-east-1" : env;
    }
}