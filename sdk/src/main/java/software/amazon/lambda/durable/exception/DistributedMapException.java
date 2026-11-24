// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.exception;

import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.lambda.durable.model.DistributedMapError;
import software.amazon.lambda.durable.model.DistributedMapStatus;

/**
 * Thrown by throwIfError when a distributed map run did not fully succeed, or when an item failed on a run that
 * otherwise succeeded.
 */
public class DistributedMapException extends DurableOperationException {
    private final DistributedMapStatus status;
    private final long failureCount;

    /** Run outcome failure describing the run status, failure count, and the run's error details. */
    public DistributedMapException(DistributedMapStatus status, long failureCount, DistributedMapError error) {
        this(status, failureCount, runMessage(status, failureCount, error), error);
    }

    /** Item failure surfacing the first failed item's error. */
    public DistributedMapException(
            DistributedMapStatus status, long failureCount, DistributedMapError error, String itemId) {
        this(status, failureCount, itemMessage(error, itemId), error);
    }

    private DistributedMapException(
            DistributedMapStatus status, long failureCount, String message, DistributedMapError error) {
        // throwIfError builds this exception from a DistributedMapSummary or DistributedMapResult. Those records
        // must be serializable, because a caller can return them from a child context or the handler. Operation is
        // not serializable, so the records do not hold it, and this exception has no operation.
        super(null, toErrorObject(error, message), message);
        this.status = status;
        this.failureCount = failureCount;
    }

    /** Returns the terminal run status. */
    public DistributedMapStatus status() {
        return status;
    }

    /** Returns the count of failed items. */
    public long failureCount() {
        return failureCount;
    }

    private static ErrorObject toErrorObject(DistributedMapError error, String message) {
        if (error == null) {
            return ErrorObject.builder()
                    .errorType(DistributedMapException.class.getName())
                    .errorMessage(message)
                    .build();
        }
        return ErrorObject.builder()
                .errorType(error.errorType())
                .errorMessage(error.errorMessage())
                .errorData(error.errorData())
                .stackTrace(error.stackTrace())
                .build();
    }

    private static String runMessage(DistributedMapStatus status, long failureCount, DistributedMapError error) {
        var message = new StringBuilder("Distributed map run ").append(status);
        if (failureCount > 0) {
            message.append(", ").append(failureCount).append(" item(s) failed");
        }
        if (error != null && hasText(error.errorMessage())) {
            message.append(": ").append(error.errorMessage());
        }
        return message.toString();
    }

    private static String itemMessage(DistributedMapError error, String itemId) {
        var type = error != null ? error.errorType() : null;
        var message = error != null ? error.errorMessage() : null;
        var result = new StringBuilder("Distributed map item ").append(itemId).append(" failed");
        if (hasText(type)) {
            result.append(": ").append(type);
        }
        if (hasText(message)) {
            result.append(": ").append(message);
        }
        return result.toString();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }
}
