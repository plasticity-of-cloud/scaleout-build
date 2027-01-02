/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentity;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.config.DockerControlPlaneConfig;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DefaultDockerLeasePolicy;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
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

class CommunityDockerLeaseServiceTest {
    private DockerControlPlaneConfig config;
    private DynamoDbClient dynamo;
    private LambdaMicrovmsClient microvms;

    @BeforeEach
    void setUp() {
        config = mock(DockerControlPlaneConfig.class);
        dynamo = mock(DynamoDbClient.class);
        microvms = mock(LambdaMicrovmsClient.class);
        when(config.sessionsTable()).thenReturn("leases");
        when(config.imageArn()).thenReturn("image");
        when(config.imageVersion()).thenReturn("1");
        when(config.executionRoleArn()).thenReturn("role");
        when(config.httpIngressArn()).thenReturn("ingress");
        when(config.vpcEgressConnectorArn()).thenReturn(java.util.Optional.empty());
        when(config.logGroupName()).thenReturn(java.util.Optional.empty());
    }

    @Test
    void derivesAndPersistsOwnershipFromTheVerifiedCaller() {
        when(microvms.runMicrovm(any(RunMicrovmRequest.class))).thenReturn(RunMicrovmResponse.builder()
                .microvmId("vm-1").endpoint("https://microvm.example").build());
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of(
                "leaseId", text("lease-1"), "callerKey", text("owner/alice"), "leaseName", text("default"),
                "microvmId", text("vm-1"), "endpoint", text("https://microvm.example"), "state", text("RUNNING"),
                "expiresAt", text("2030-01-01T00:00:00Z"), "version", text("1"))).build());
        CommunityDockerLeaseService service = new CommunityDockerLeaseService(config, dynamo, microvms,
                new DefaultDockerLeasePolicy());

        service.create(new CallerIdentity("arn:aws:iam::123:user/alice", "arn:aws:iam::123:user/alice",
                "owner/alice", null, true, null));

        ArgumentCaptor<PutItemRequest> put = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(put.capture());
        assertThat(put.getValue().item().get("callerKey").s()).isEqualTo("owner/alice");
        verify(microvms).runMicrovm(any(RunMicrovmRequest.class));
    }

    private static AttributeValue text(String value) { return AttributeValue.builder().s(value).build(); }
}
