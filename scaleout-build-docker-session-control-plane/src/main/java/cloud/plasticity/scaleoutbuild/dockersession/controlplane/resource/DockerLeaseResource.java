/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.resource;

import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentity;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.service.CommunityDockerLeaseService;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.container.ContainerRequestContext;

/** Typed authenticated HTTP API for community Docker MicroVM leases. */
@Path("/docker-leases")
@Produces(MediaType.APPLICATION_JSON)
public class DockerLeaseResource {
    @Inject CommunityDockerLeaseService leases;
    @Context ContainerRequestContext request;

    @POST
    public Response create() { return Response.status(Response.Status.CREATED).entity(leases.create(caller())).build(); }

    @GET
    @Path("/{id}")
    public Response status(@PathParam("id") String id) { return Response.ok(leases.status(id, caller())).build(); }

    @POST
    @Path("/{id}/token")
    public Response token(@PathParam("id") String id) { return Response.ok(leases.token(id, caller())).build(); }

    @POST
    @Path("/{id}/suspend")
    public Response suspend(@PathParam("id") String id) { return Response.accepted(leases.suspend(id, caller())).build(); }

    @POST
    @Path("/{id}/resume")
    public Response resume(@PathParam("id") String id) { return Response.accepted(leases.resume(id, caller())).build(); }

    @DELETE
    @Path("/{id}")
    public Response close(@PathParam("id") String id) { return Response.ok(leases.close(id, caller())).build(); }

    private CallerIdentity caller() { return (CallerIdentity) request.getProperty(CallerIdentity.PROPERTY); }
}
