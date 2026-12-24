// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.annotations.Experimental;

/** Thrown when a DAG task name breaks the task-name rules. */
@Experimental
public class DagInvalidTaskNameException extends DagException {
    public DagInvalidTaskNameException(Operation operation, String message) {
        super(operation, DagInvalidTaskNameException.class.getName(), message);
    }

    DagInvalidTaskNameException(Operation operation, ErrorObject errorObject) {
        super(operation, errorObject);
    }
}
