// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.annotations.Experimental;

/** Thrown when two tasks of one DAG have the same name. */
@Experimental
public class DagDuplicateTaskException extends DagException {
    public DagDuplicateTaskException(Operation operation, String message) {
        super(operation, DagDuplicateTaskException.class.getName(), message);
    }

    DagDuplicateTaskException(Operation operation, ErrorObject errorObject) {
        super(operation, errorObject);
    }
}
