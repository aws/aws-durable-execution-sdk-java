// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.annotations.Experimental;

/** Thrown when a task depends on a handle that this DAG's registration did not create. */
@Experimental
public class DagForeignDependencyException extends DagException {
    public DagForeignDependencyException(Operation operation, String message) {
        super(operation, DagForeignDependencyException.class.getName(), message);
    }

    DagForeignDependencyException(Operation operation, ErrorObject errorObject) {
        super(operation, errorObject);
    }
}
