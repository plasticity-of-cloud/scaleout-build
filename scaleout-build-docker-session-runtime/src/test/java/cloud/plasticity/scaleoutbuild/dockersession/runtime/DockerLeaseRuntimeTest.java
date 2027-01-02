/* Copyright © 2027 Plasticity.Cloud Limited. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DefaultDockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseState;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;

class DockerLeaseRuntimeTest {
    private static final Instant NOW = Instant.parse("2027-01-02T00:00:00Z");
    private static final DockerLeaseSubject ALICE = new DockerLeaseSubject("caller/alice",
            "arn:aws:iam::123:role/Developer", "123");

    @Test
    void persistsOnlyServerDerivedOwnershipAndNeverAnIngressToken() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        LambdaMicrovmsClient microvms = mock(LambdaMicrovmsClient.class);
        when(microvms.runMicrovm(any(RunMicrovmRequest.class))).thenReturn(RunMicrovmResponse.builder()
                .microvmId("vm-1").endpoint("https://microvm.example").build());
        DockerLeaseRuntime runtime = runtime(store, microvms);

        DockerLeaseRuntimeView response = runtime.create(ALICE, "default");

        DockerLease persisted = store.get(response.leaseId()).orElseThrow();
        assertThat(persisted.subject()).isEqualTo(ALICE);
        assertThat(persisted.organizationId()).isEqualTo("123");
        assertThat(persisted.createdAt()).isEqualTo(NOW);
        assertThat(persisted.state()).isEqualTo(DockerLeaseState.RUNNING);
        assertThat(response.authToken()).isNull();
        verify(microvms).runMicrovm(any(RunMicrovmRequest.class));
    }

    @Test
    void refuses_access_to_a_lease_owned_by_another_caller() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        DockerLease lease = new DockerLease("lease-1", "default", ALICE, "123", "vm-1", "https://microvm.example",
                DockerLeaseState.RUNNING, NOW, NOW.plusSeconds(3600), null, 1);
        assertThat(store.create(lease)).isTrue();
        DockerLeaseRuntime runtime = runtime(store, mock(LambdaMicrovmsClient.class));
        DockerLeaseSubject bob = new DockerLeaseSubject("caller/bob", "arn:aws:iam::123:role/Bob", "123");

        assertThatThrownBy(() -> runtime.status("lease-1", bob))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Docker lease not found");
    }

    @Test
    void reconciles_a_suspended_microvm_with_a_conditional_store_transition() {
        InMemoryLeaseStore store = new InMemoryLeaseStore();
        DockerLease lease = new DockerLease("lease-1", "default", ALICE, "123", "vm-1", "https://microvm.example",
                DockerLeaseState.SUSPENDING, NOW, NOW.plusSeconds(3600), null, 1);
        assertThat(store.create(lease)).isTrue();
        LambdaMicrovmsClient microvms = mock(LambdaMicrovmsClient.class);
        when(microvms.getMicrovm(any(GetMicrovmRequest.class))).thenReturn(GetMicrovmResponse.builder()
                .state(MicrovmState.SUSPENDED).build());
        DockerLeaseRuntime runtime = runtime(store, microvms);

        DockerLeaseRuntimeView response = runtime.status("lease-1", ALICE);

        assertThat(response.state()).isEqualTo("SUSPENDED");
        assertThat(store.get("lease-1").orElseThrow().version()).isEqualTo(2);
    }

    private static DockerLeaseRuntime runtime(DockerLeaseStore store, LambdaMicrovmsClient microvms) {
        return new DockerLeaseRuntime(settings(), store, microvms, new DefaultDockerLeasePolicy(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }
    private static DockerLeaseRuntimeSettings settings() {
        return new DockerLeaseRuntimeSettings("leases", "image", "1", "role", "ingress", Optional.empty(), Optional.empty());
    }

    private static final class InMemoryLeaseStore implements DockerLeaseStore {
        private final Map<String, DockerLease> leases = new HashMap<>();

        @Override public Optional<DockerLease> get(String leaseId) { return Optional.ofNullable(leases.get(leaseId)); }
        @Override public boolean create(DockerLease lease) { return leases.putIfAbsent(lease.leaseId(), lease) == null; }
        @Override public void replace(DockerLease expected, DockerLease updated) {
            if (!leases.replace(expected.leaseId(), expected, updated)) {
                throw new ConcurrentDockerLeaseTransitionException(expected.leaseId());
            }
        }
    }
}
