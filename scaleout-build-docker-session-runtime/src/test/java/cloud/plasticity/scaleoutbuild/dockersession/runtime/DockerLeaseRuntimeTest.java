/*
 * Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DefaultDockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;

class DockerLeaseRuntimeTest {
    @Test
    void persistsOnlyServerDerivedOwnershipAndNeverAnIngressToken() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        LambdaMicrovmsClient microvms = mock(LambdaMicrovmsClient.class);
        when(microvms.runMicrovm(any(RunMicrovmRequest.class))).thenReturn(RunMicrovmResponse.builder()
                .microvmId("vm-1").endpoint("https://microvm.example").build());
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of(
                "leaseId", text("lease-1"), "callerKey", text("caller/alice"), "organizationId", text("123"),
                "leaseName", text("default"), "microvmId", text("vm-1"), "endpoint", text("https://microvm.example"),
                "state", text("RUNNING"), "expiresAt", text("2027-01-02T08:00:00Z"), "version", text("1"))).build());
        DockerLeaseRuntime runtime = new DockerLeaseRuntime(settings(), dynamo, microvms,
                new DefaultDockerLeasePolicy(), java.time.Clock.fixed(Instant.parse("2027-01-02T00:00:00Z"), ZoneOffset.UTC));

        runtime.create(new DockerLeaseSubject("caller/alice", "arn:aws:iam::123:role/Developer", "123"), "default");

        ArgumentCaptor<PutItemRequest> request = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(request.capture());
        assertThat(request.getValue().item()).containsEntry("callerKey", text("caller/alice"))
                .containsEntry("organizationId", text("123")).doesNotContainKey("authToken");
        verify(microvms).runMicrovm(any(RunMicrovmRequest.class));
    }

    private static DockerLeaseRuntimeSettings settings() {
        return new DockerLeaseRuntimeSettings("leases", "image", "1", "role", "ingress", Optional.empty(), Optional.empty());
    }
    private static AttributeValue text(String value) { return AttributeValue.builder().s(value).build(); }
}
