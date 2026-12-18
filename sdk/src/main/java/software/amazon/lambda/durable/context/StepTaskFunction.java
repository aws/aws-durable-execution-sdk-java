// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import software.amazon.lambda.durable.StepContext;
import software.amazon.lambda.durable.annotations.Experimental;

/**
 * The function of a DAG step task. It receives the resolved data dependencies first, also when the task has none.
 *
 * @param <T> the step result type
 */
@Experimental
@FunctionalInterface
public interface StepTaskFunction<T> {
    @Experimental
    T apply(Deps deps, StepContext context);
}
