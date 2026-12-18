// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.annotations.Experimental;

/**
 * Base class of the errors that a DAG raises during registration.
 *
 * <p>Each subclass is an operation error of the DAG container. The SDK rebuilds the original subclass from the
 * checkpointed error.
 */
@Experimental
public abstract class DagException extends DurableOperationException {
    DagException(Operation operation, String errorType, String message) {
        super(
                operation,
                ErrorObject.builder().errorType(errorType).errorMessage(message).build(),
                message);
    }

    /**
     * Rebuilds the DAG error that a checkpointed error object names.
     *
     * @param operation the failed DAG container operation
     * @param errorObject the checkpointed error
     * @return the original DAG error type, or {@link ChildContextFailedException} when the type is not a DAG error
     */
    @Experimental
    public static DurableOperationException reconstruct(Operation operation, ErrorObject errorObject) {
        var type = errorObject != null ? errorObject.errorType() : null;
        var message = errorObject != null ? errorObject.errorMessage() : null;
        if (DagInvalidTaskNameException.class.getName().equals(type)) {
            return new DagInvalidTaskNameException(operation, message);
        } else if (DagDuplicateTaskException.class.getName().equals(type)) {
            return new DagDuplicateTaskException(operation, message);
        } else if (DagForeignDependencyException.class.getName().equals(type)) {
            return new DagForeignDependencyException(operation, message);
        } else if (DagCycleException.class.getName().equals(type)) {
            return new DagCycleException(operation, message);
        } else if (DagRegistrationClosedException.class.getName().equals(type)) {
            return new DagRegistrationClosedException(operation, message);
        }
        return new ChildContextFailedException(operation);
    }
}
