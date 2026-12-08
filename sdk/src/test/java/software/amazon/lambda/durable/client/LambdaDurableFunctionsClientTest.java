// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CheckpointDurableExecutionResponse;
import software.amazon.awssdk.services.lambda.model.GetDurableExecutionStateResponse;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.awssdk.services.lambda.model.PauseDurableExecutionRequest;

class LambdaDurableFunctionsClientTest {

    @Test
    void pauseExecutionSendsTheRequestToLambda() {
        var lambda = mock(LambdaClient.class);
        var client = new LambdaDurableFunctionsClient(lambda);

        client.pauseExecution("arn", "client-token", "Step \"flaky\" failed attempt 2");

        var request = ArgumentCaptor.forClass(PauseDurableExecutionRequest.class);
        verify(lambda).pauseDurableExecution(request.capture());
        assertEquals("arn", request.getValue().durableExecutionArn());
        assertEquals("client-token", request.getValue().clientToken());
        assertEquals("Step \"flaky\" failed attempt 2", request.getValue().reason());
    }

    @Test
    void customClientCannotPauseByDefault() {
        var client = new DurableExecutionClient() {
            @Override
            public CheckpointDurableExecutionResponse checkpoint(
                    String arn, String token, List<OperationUpdate> updates) {
                return null;
            }

            @Override
            public GetDurableExecutionStateResponse getExecutionState(String arn, String token, String marker) {
                return null;
            }
        };

        assertThrows(UnsupportedOperationException.class, () -> client.pauseExecution("arn", "client-token", "reason"));
    }
}
