/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.controlplane;

import cloud.plasticity.scaleoutbuild.controlplane.api.AdminApi;
import cloud.plasticity.scaleoutbuild.controlplane.api.ArtifactDescriptor;
import cloud.plasticity.scaleoutbuild.controlplane.api.ArtifactDownload;
import cloud.plasticity.scaleoutbuild.controlplane.api.ArtifactListResponse;
import cloud.plasticity.scaleoutbuild.controlplane.api.BuildSpec;
import cloud.plasticity.scaleoutbuild.controlplane.api.BuildState;
import cloud.plasticity.scaleoutbuild.controlplane.api.BuildStatus;
import cloud.plasticity.scaleoutbuild.controlplane.api.CellState;
import cloud.plasticity.scaleoutbuild.controlplane.api.CellStatus;
import cloud.plasticity.scaleoutbuild.controlplane.api.CreateBuildRequest;
import cloud.plasticity.scaleoutbuild.controlplane.api.CreateBuildResponse;
import cloud.plasticity.scaleoutbuild.controlplane.api.ErrorResponse;
import cloud.plasticity.scaleoutbuild.controlplane.api.InputDescriptor;
import cloud.plasticity.scaleoutbuild.controlplane.api.LogEvent;
import cloud.plasticity.scaleoutbuild.controlplane.api.RequestedResources;
import cloud.plasticity.scaleoutbuild.controlplane.api.StreamEndReason;
import cloud.plasticity.scaleoutbuild.controlplane.api.UploadTarget;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Registers the wire DTOs for reflection in the native image.
 *
 * <p>Needed because {@link cloud.plasticity.scaleoutbuild.controlplane.api.BuildApi} methods return
 * {@code jakarta.ws.rs.core.Response} rather than a concrete type. Quarkus auto-registers types it can
 * infer from a REST method signature; with a raw {@code Response} there is nothing to infer, so in a
 * native image Jackson finds no serializer and every response body fails:
 *
 * <pre>
 *   Jackson was unable to serialize type 'ErrorResponse' ... No serializer found ... This appears to be
 *   a native image, in which case you may need to configure reflection for the class
 * </pre>
 *
 * <p>Adding {@code quarkus.index-dependency} for the API module is necessary but <em>not sufficient</em>:
 * indexing makes the classes discoverable, while this annotation is what actually causes reflection
 * metadata to be emitted for them.
 *
 * <p>Declared here, in the service module, using {@code targets} rather than annotating each record
 * where it lives. The API module is also consumed by the Maven plugin, which must not acquire a
 * dependency on Quarkus runtime annotations just so the service can be compiled to a native binary.
 * Reflection configuration is the native image's concern, so it belongs to the module that builds one.
 *
 * <p>JVM mode never needed any of this, which is why it stayed invisible until the first native
 * deployment. Health checks passed throughout — Quarkus serves those itself — while every {@code /builds}
 * response returned HTTP 500.
 *
 * <p>{@code WireContractReflectionTest} asserts this list stays complete as the API changes, since a
 * missing entry is otherwise a runtime 500 in native mode only.
 */
@RegisterForReflection(targets = {
    AdminApi.class,
    AdminApi.TriggerImageBuildRequest.class,
    AdminApi.ImageBuildResponse.class,
    ArtifactDescriptor.class,
    ArtifactDownload.class,
    ArtifactListResponse.class,
    ArtifactListResponse.CellArtifacts.class,
    BuildSpec.class,
    BuildState.class,
    BuildStatus.class,
    CellState.class,
    CellStatus.class,
    CreateBuildRequest.class,
    CreateBuildResponse.class,
    ErrorResponse.class,
    InputDescriptor.class,
    LogEvent.class,
    LogEvent.Type.class,
    RequestedResources.class,
    StreamEndReason.class,
    UploadTarget.class,
})
public final class WireContractReflectionConfig {

    private WireContractReflectionConfig() {
    }
}
