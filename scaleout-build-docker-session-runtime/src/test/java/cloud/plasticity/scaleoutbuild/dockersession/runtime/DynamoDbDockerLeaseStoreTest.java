/* Copyright © 2027 Plasticity.Cloud Limited. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseState;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

class DynamoDbDockerLeaseStoreTest {
    private static final Instant CREATED = Instant.parse("2027-01-02T00:00:00Z");
    private static final DockerLease LEASE = new DockerLease("lease-1", "default",
            new DockerLeaseSubject("caller/alice", "arn:aws:iam::123:role/Developer", "123"), "123",
            "vm-1", "https://microvm.example", DockerLeaseState.RUNNING, CREATED,
            CREATED.plusSeconds(3600), null, 1);

    @Test
    void writes_durable_generic_lease_fields_without_ingress_tokens() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        DynamoDbDockerLeaseStore store = new DynamoDbDockerLeaseStore(dynamo, "leases");

        assertThat(store.create(LEASE)).isTrue();

        ArgumentCaptor<PutItemRequest> request = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(request.capture());
        Map<String, AttributeValue> item = request.getValue().item();
        assertThat(item).containsEntry("createdAt", text(CREATED.toString()))
                .containsEntry("roleArn", text("arn:aws:iam::123:role/Developer"))
                .containsEntry("accountId", text("123"))
                .doesNotContainKey("authToken");
    }

    @Test
    void rejects_stale_replacements_with_a_runtime_concurrency_exception() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        when(dynamo.putItem(any(PutItemRequest.class))).thenThrow(ConditionalCheckFailedException.builder().build());
        DynamoDbDockerLeaseStore store = new DynamoDbDockerLeaseStore(dynamo, "leases");
        DockerLease updated = new DockerLease(LEASE.leaseId(), LEASE.leaseName(), LEASE.subject(), LEASE.organizationId(),
                LEASE.microvmId(), LEASE.endpoint(), DockerLeaseState.SUSPENDING, LEASE.createdAt(), LEASE.expiresAt(), null, 2);

        assertThatThrownBy(() -> store.replace(LEASE, updated))
                .isInstanceOf(ConcurrentDockerLeaseTransitionException.class)
                .hasMessage("Docker lease state changed concurrently: lease-1");

        ArgumentCaptor<PutItemRequest> request = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(request.capture());
        assertThat(request.getValue().conditionExpression()).isEqualTo("#state = :expectedState AND #version = :expectedVersion");
    }

    private static AttributeValue text(String value) { return AttributeValue.builder().s(value).build(); }
}
