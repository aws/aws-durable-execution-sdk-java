// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class OperationIdGeneratorTest {

    @Test
    void missingLogicalContextIdFallsBackToContextId() {
        var ids = new OperationIdGenerator("ctx", null).nextOperationIds();

        assertEquals("ctx-1", ids.logicalOperationId());
        assertEquals(OperationIdGenerator.hashOperationId("ctx-1"), ids.operationId());
    }
}
