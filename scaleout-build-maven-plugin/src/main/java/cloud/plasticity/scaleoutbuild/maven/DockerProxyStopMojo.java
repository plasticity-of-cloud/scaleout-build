/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.maven;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

/** Stops the loopback proxy started by {@code docker-proxy}. Safe to call when none is running. */
@Mojo(name = "docker-proxy-stop",
        defaultPhase = org.apache.maven.plugins.annotations.LifecyclePhase.POST_INTEGRATION_TEST)
public final class DockerProxyStopMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Override
    public void execute() {
        String key = project.getBasedir().getAbsolutePath();
        DockerProxySupport.stop(key);
        System.clearProperty("scaleout.docker.host");
        System.clearProperty("docker.host");
        getLog().info("Scaleout Docker proxy stopped");
    }
}