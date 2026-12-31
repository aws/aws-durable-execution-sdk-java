// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.model;

import software.amazon.awssdk.services.lambda.model.OperationType;

/**
 * Identifies a durable operation by its unique ID, human-readable name, type and sub-type.
 *
 * @param operationId unique sequential identifier for the operation within an execution
 * @param name human-readable name for the operation
 * @param subType the built-in sub-type, which also determines the operation type and how the SDK handles the operation
 * @param customSubType the sub-type chosen by the caller, or null or empty to record the built-in one
 */
public record OperationIdentifier(String operationId, String name, OperationSubType subType, String customSubType) {

    /** Creates an identifier that records the built-in sub-type. */
    public OperationIdentifier(String operationId, String name, OperationSubType subType) {
        this(operationId, name, subType, null);
    }

    /** Returns the operation type derived from the sub-type. */
    public OperationType operationType() {
        return subType.getOperationType();
    }

    /** Returns the sub-type to record in checkpoints and pass to plugins. */
    public String subTypeValue() {
        return customSubType == null || customSubType.isEmpty() ? subType.getValue() : customSubType;
    }

    /** Creates an identifier with the given sub-type. */
    public static OperationIdentifier of(String operationId, String name, OperationSubType subType) {
        return new OperationIdentifier(operationId, name, subType);
    }
}
