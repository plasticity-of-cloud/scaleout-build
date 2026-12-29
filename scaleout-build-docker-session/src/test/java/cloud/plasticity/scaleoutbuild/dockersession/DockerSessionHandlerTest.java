/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenRequest;

class DockerSessionHandlerTest {

    private LambdaMicrovmsClient microvms;
    private DynamoDbClient dynamoDb;
    private DockerSessionHandler handler;

    @BeforeEach
    void setUp() {
        microvms = mock(LambdaMicrovmsClient.class);
        dynamoDb = mock(DynamoDbClient.class);
        handler = new DockerSessionHandler(microvms, dynamoDb, "sessions", "image-arn", "7",
                "execution-role", "http-ingress", "", "/logs/docker", 600);
    }

    @Test
    void create_launchesOneMicrovmAndPersistsRandomSession() {
        when(microvms.runMicrovm(any(RunMicrovmRequest.class))).thenReturn(RunMicrovmResponse.builder()
                .microvmId("microvm-1").endpoint("https://microvm.example").build());

        Map<String, Object> created = handler.handleRequest(Map.of("action", "create"), null);

        assertThat(created).containsEntry("microvmId", "microvm-1")
                .containsEntry("endpoint", "https://microvm.example")
                .containsEntry("state", "STARTING");
        assertThat((String) created.get("sessionId")).matches("[0-9a-f-]{36}");
        verify(dynamoDb).putItem(any(PutItemRequest.class));
        verify(microvms).runMicrovm(any(RunMicrovmRequest.class));
    }

    @Test
    void refresh_mintsPortScopedTokenForRunningMicrovm() {
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of(
                "sessionId", string("session-1"), "microvmId", string("microvm-1"),
                "endpoint", string("https://stored.example"), "expiresAt", string("2030-01-01T00:00:00Z")))
                .build());
        when(microvms.getMicrovm(any(GetMicrovmRequest.class))).thenReturn(GetMicrovmResponse.builder()
                .state(MicrovmState.RUNNING).endpoint("https://live.example").build());
        when(microvms.createMicrovmAuthToken(any(CreateMicrovmAuthTokenRequest.class))).thenReturn(CreateMicrovmAuthTokenResponse.builder()
                .authToken(Map.of("X-aws-proxy-auth", "secret-token")).build());

        Map<String, Object> refreshed = handler.handleRequest(
                Map.of("action", "refresh", "sessionId", "session-1"), null);

        assertThat(refreshed).containsEntry("endpoint", "https://live.example")
                .containsEntry("authToken", "secret-token").containsEntry("state", "RUNNING");
        verify(microvms).createMicrovmAuthToken(any(CreateMicrovmAuthTokenRequest.class));
    }

    @Test
    void refresh_rejectsAterminatedMicrovmWithoutMintingToken() {
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of(
                "microvmId", string("microvm-1"))).build());
        when(microvms.getMicrovm(any(GetMicrovmRequest.class))).thenReturn(GetMicrovmResponse.builder()
                .state(MicrovmState.TERMINATED).build());

        assertThatThrownBy(() -> handler.handleRequest(
                Map.of("action", "refresh", "sessionId", "session-1"), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("TERMINATED");
    }

    @Test
    void close_isIdempotentForUnknownSession() {
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of()).build());

        assertThat(handler.handleRequest(Map.of("action", "close", "sessionId", "missing"), null))
                .containsEntry("state", "NOT_FOUND");
    }

    @Test
    void rejectsAnUnknownAction() {
        assertThatThrownBy(() -> handler.handleRequest(Map.of("action", "delete-everything"), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported action");
    }

    private static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
