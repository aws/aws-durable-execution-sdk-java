// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.client;

import java.util.List;
import software.amazon.awssdk.services.lambda.model.CheckpointDurableExecutionResponse;
import software.amazon.awssdk.services.lambda.model.GetDurableExecutionStateResponse;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.lambda.durable.annotations.Experimental;

/**
 * Client interface for communicating with the Lambda Durable Functions backend.
 *
 * <p>Provides checkpoint and state-retrieval operations used internally by the SDK.
 */
public interface DurableExecutionClient {

    /**
     * Sends a batch of operation updates to the backend.
     *
     * @param arn the durable execution ARN
     * @param token the checkpoint token
     * @param updates the operation updates to send
     * @return the checkpoint response
     */
    CheckpointDurableExecutionResponse checkpoint(String arn, String token, List<OperationUpdate> updates);

    /**
     * Retrieves the current execution state from the backend.
     *
     * @param arn the durable execution ARN
     * @param checkpointToken the checkpoint token
     * @param marker pagination marker, or null for the first page
     * @return the execution state response
     */
    GetDurableExecutionStateResponse getExecutionState(String arn, String checkpointToken, String marker);

    /**
     * Asks Lambda to pause the durable execution.
     *
     * <p>The default implementation throws {@link UnsupportedOperationException}. A step whose retry decision asks to
     * pause then logs a warning and retries as usual. A client that can pause overrides this method.
     *
     * @param arn the durable execution ARN
     * @param clientToken idempotency token for the pause request
     * @param reason why the execution is paused, recorded in the execution history
     * @apiNote <b>Experimental.</b> This API is experimental and may be changed or removed in future releases without a
     *     major-version bump.
     */
    @Experimental
    default void pauseExecution(String arn, String clientToken, String reason) {
        throw new UnsupportedOperationException("This DurableExecutionClient cannot pause an execution");
    }
}
