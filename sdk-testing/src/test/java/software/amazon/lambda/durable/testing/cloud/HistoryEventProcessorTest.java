// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.testing.cloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambda.model.Event;
import software.amazon.awssdk.services.lambda.model.EventResult;
import software.amazon.awssdk.services.lambda.model.EventType;
import software.amazon.awssdk.services.lambda.model.ExecutionSucceededDetails;
import software.amazon.awssdk.services.lambda.model.RetryDetails;
import software.amazon.awssdk.services.lambda.model.StepSucceededDetails;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.serde.JacksonSerDes;

class HistoryEventProcessorTest {

    private final HistoryEventProcessor processor = new HistoryEventProcessor();

    @Test
    void pausedAndResumedEventsAreLifecycleEventsAndKeepStepResults() {
        var events = List.of(
                event(EventType.EXECUTION_STARTED, null, null),
                stepStarted("1", "charge-payment"),
                stepSucceeded("1", "charge-payment", "\"saved-result\""),
                event(EventType.EXECUTION_PAUSED, null, null),
                event(EventType.INVOCATION_COMPLETED, null, null),
                event(EventType.EXECUTION_RESUMED, null, null),
                executionSucceeded("\"done\""));

        var result = processor.processEvents(events, TypeToken.get(String.class), new JacksonSerDes());

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals("done", result.getResult(String.class));
        assertEquals(1, result.getOperations().size());
        var step = result.getOperation("charge-payment");
        assertEquals("saved-result", step.getStepResult(String.class));
        assertEquals(1, step.getAttempt());
        assertNull(result.getError().orElse(null));
    }

    private static Event event(EventType type, String id, String name) {
        return Event.builder()
                .eventType(type)
                .eventId(1)
                .eventTimestamp(Instant.EPOCH)
                .id(id)
                .name(name)
                .build();
    }

    private static Event stepStarted(String id, String name) {
        return Event.builder()
                .eventType(EventType.STEP_STARTED)
                .eventId(2)
                .eventTimestamp(Instant.EPOCH)
                .id(id)
                .name(name)
                .build();
    }

    private static Event stepSucceeded(String id, String name, String payload) {
        return Event.builder()
                .eventType(EventType.STEP_SUCCEEDED)
                .eventId(3)
                .eventTimestamp(Instant.EPOCH)
                .id(id)
                .name(name)
                .stepSucceededDetails(StepSucceededDetails.builder()
                        .result(EventResult.builder().payload(payload).build())
                        .retryDetails(RetryDetails.builder().currentAttempt(1).build())
                        .build())
                .build();
    }

    private static Event executionSucceeded(String payload) {
        return Event.builder()
                .eventType(EventType.EXECUTION_SUCCEEDED)
                .eventId(4)
                .eventTimestamp(Instant.EPOCH)
                .executionSucceededDetails(ExecutionSucceededDetails.builder()
                        .result(EventResult.builder().payload(payload).build())
                        .build())
                .build();
    }
}
