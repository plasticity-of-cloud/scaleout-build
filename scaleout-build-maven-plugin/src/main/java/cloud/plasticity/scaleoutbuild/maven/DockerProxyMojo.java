/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.maven;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

/**
 * Starts a loopback Docker proxy for a dedicated remote MicroVM and exposes its address as
 * {@code scaleout.docker.host}.
 *
 * <p>Bind this goal to {@code initialize}. A later Docker Maven plugin goal can then use:
 *
 * <pre>
 * &lt;dockerHost&gt;${scaleout.docker.host}&lt;/dockerHost&gt;
 * </pre>
 *
 * Bind {@code docker-proxy-stop} to {@code post-integration-test} to close the session. A JVM
 * shutdown hook is also installed, so an aborted Maven build does not leave the MicroVM running.
 */
@Mojo(name = "docker-proxy", defaultPhase = org.apache.maven.plugins.annotations.LifecyclePhase.INITIALIZE)
public final class DockerProxyMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(property = "scaleout.docker.sessionFunctionArn",
            defaultValue = "${env.SCALEOUT_DOCKER_SESSION_FUNCTION_ARN}")
    private String functionArn;

    @Parameter(property = "scaleout.awsRegion", defaultValue = "${env.AWS_REGION}")
    private String region;

    @Parameter(property = "scaleout.docker.waitSeconds", defaultValue = "120")
    private int waitSeconds;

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
        String host = running.proxy().dockerHost();
        project.getProperties().setProperty("scaleout.docker.host", host);
        System.setProperty("scaleout.docker.host", host);
        System.setProperty("docker.host", host);
        getLog().info("Scaleout Docker proxy ready at " + host
                + " (session " + running.sessionId() + ")");
    }

    private String region() {
        if (region != null && !region.isBlank()) {
            return region;
        }
        String env = System.getenv("AWS_DEFAULT_REGION");
        return env == null || env.isBlank() ? "us-east-1" : env;
    }
}