// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.annotations.Experimental;

/** Thrown when the task dependencies of a DAG form a cycle. */
@Experimental
public class DagCycleException extends DagException {
    public DagCycleException(Operation operation, String message) {
        super(operation, DagCycleException.class.getName(), message);
    }

    DagCycleException(Operation operation, ErrorObject errorObject) {
        super(operation, errorObject);
    }
}
