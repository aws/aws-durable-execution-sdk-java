// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import software.amazon.lambda.durable.DurableFuture;

/** Starts the native operation of a task under the task's explicit ID. Internal. */
@FunctionalInterface
interface TaskStarter<T> {
    DurableFuture<T> start(DurableContextImpl context, String explicitOperationId, Deps deps);
}
