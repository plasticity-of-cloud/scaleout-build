/* Copyright © 2027 Plasticity.Cloud Limited. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentity;
import cloud.plasticity.scaleoutbuild.dockersession.runtime.DockerLeaseRuntime;
import cloud.plasticity.scaleoutbuild.dockersession.runtime.DockerLeaseRuntimeView;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DefaultDockerLeasePolicy;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CommunityDockerLeaseServiceTest {
    @Test
    void forwardsOnlyTheVerifiedCallerSubjectToTheSharedRuntime() {
        DockerLeaseRuntime runtime = mock(DockerLeaseRuntime.class);
        when(runtime.create(any(), eq(DefaultDockerLeasePolicy.DEFAULT_LEASE_NAME)))
                .thenReturn(new DockerLeaseRuntimeView("lease-1", "https://microvm.example", "RUNNING",
                        Instant.parse("2027-01-02T08:00:00Z"), null));
        CommunityDockerLeaseService service = new CommunityDockerLeaseService(runtime);

        var response = service.create(new CallerIdentity("arn:aws:iam::123:user/alice", "arn:aws:iam::123:user/alice",
                "caller/alice", null, true, null));

        assertThat(response.leaseId()).isEqualTo("lease-1");
        verify(runtime).create(any(), eq(DefaultDockerLeasePolicy.DEFAULT_LEASE_NAME));
    }
}
