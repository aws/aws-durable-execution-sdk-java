// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.examples.step;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

class DefaultRetryStrategyExampleTest {

    @Test
    void stepsDoNotRetryByDefaultAndCanOptIn() {
        var runner = LocalDurableTestRunner.create(Object.class, new DefaultRetryStrategyExample());

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals("failed-without-retry, attempts=2", result.getResult(String.class));
        assertEquals(
                OperationStatus.FAILED,
                runner.getOperation("no-retry-by-default").getStatus());
        assertEquals(1, runner.getOperation("no-retry-by-default").getAttempt());
        assertEquals(
                OperationStatus.SUCCEEDED, runner.getOperation("retry-override").getStatus());
    }
}
