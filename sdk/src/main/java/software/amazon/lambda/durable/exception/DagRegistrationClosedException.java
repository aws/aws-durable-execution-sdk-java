// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.annotations.Experimental;

/** Thrown when a task method is called after the DAG's registration callback returned. */
@Experimental
public class DagRegistrationClosedException extends DagException {
    public DagRegistrationClosedException(Operation operation, String message) {
        super(operation, DagRegistrationClosedException.class.getName(), message);
    }

    DagRegistrationClosedException(Operation operation, ErrorObject errorObject) {
        super(operation, errorObject);
    }
}
