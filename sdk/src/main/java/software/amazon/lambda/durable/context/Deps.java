// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import software.amazon.lambda.durable.annotations.Experimental;

/** The resolved results of the data dependencies of a DAG task. */
@Experimental
public final class Deps {
    private final Map<TaskHandle<?>, Object> results;

    Deps(Map<TaskHandle<?>, Object> results) {
        this.results = Collections.unmodifiableMap(new HashMap<>(results));
    }

    /**
     * Returns the result of a dependency.
     *
     * @param handle the handle of the dependency
     * @param <T> the result type of the dependency
     * @return the result, or empty when the result is null or the dependency did not succeed
     */
    @SuppressWarnings("unchecked")
    @Experimental
    public <T> Optional<T> get(TaskHandle<T> handle) {
        return Optional.ofNullable((T) results.get(handle));
    }
}
