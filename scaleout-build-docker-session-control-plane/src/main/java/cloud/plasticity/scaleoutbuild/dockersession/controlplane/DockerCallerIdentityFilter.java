/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane;

import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentity;
import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentityResolver;
import cloud.plasticity.scaleoutbuild.controlplane.auth.UnauthenticatedException;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.config.DockerControlPlaneConfig;
import io.smallrye.config.ConfigMapping;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.databind.ObjectMapper;

/** Fails closed unless Lambda Web Adapter supplied the verified Function URL request context. */
@Provider
@Priority(Priorities.AUTHENTICATION)
public final class DockerCallerIdentityFilter implements ContainerRequestFilter {
    static final String REQUEST_CONTEXT_HEADER = "x-amzn-request-context";

    @Inject ObjectMapper objectMapper;
    @Inject Instance<DockerControlPlaneConfig> config;

    @Override
    public void filter(ContainerRequestContext request) {
        String path = request.getUriInfo().getPath();
        if (path.startsWith("q/health") || path.startsWith("/q/health")) return;
        try {
            CallerIdentity identity = new CallerIdentityResolver(objectMapper)
                    .resolve(request.getHeaderString(REQUEST_CONTEXT_HEADER));
            request.setProperty(CallerIdentity.PROPERTY, identity);
        } catch (UnauthenticatedException failure) {
            DockerControlPlaneConfig.Auth auth = config.get().auth();
            if (auth.allowDevPrincipal() && auth.devPrincipalArn().filter(value -> !value.isBlank()).isPresent()) {
                request.setProperty(CallerIdentity.PROPERTY,
                        CallerIdentityResolver.of(auth.devPrincipalArn().orElseThrow(), null, null));
                return;
            }
            request.abortWith(Response.status(Response.Status.UNAUTHORIZED).build());
        }
    }
}
