// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import software.amazon.lambda.durable.DurableFuture;
import software.amazon.lambda.durable.annotations.Experimental;
import software.amazon.lambda.durable.execution.OperationIdGenerator;

/**
 * A task of a DAG. The chainable methods add dependencies and settings while the DAG registers its tasks.
 *
 * @param <T> the task result type
 */
@Experimental
public class TaskHandle<T> {
    private final DagContext owner;
    private final String name;
    private final String taskId;
    private final TaskStarter<T> starter;
    private final Set<TaskHandle<?>> dataDeps = new LinkedHashSet<>();
    private final Set<TaskHandle<?>> orderingDeps = new LinkedHashSet<>();
    private TriggerRule triggerRule = TriggerRule.ALL_SUCCESS;
    private Predicate<Deps> runIf;

    TaskHandle(DagContext owner, String name, String taskId, TaskStarter<T> starter) {
        this.owner = owner;
        this.name = name;
        this.taskId = taskId;
        this.starter = starter;
    }

    /** Adds ordering dependencies. They take part in the trigger rule but add no value to {@link Deps}. */
    @Experimental
    public TaskHandle<T> after(TaskHandle<?>... deps) {
        owner.checkOpenAndOwned(deps);
        orderingDeps.addAll(List.of(deps));
        return this;
    }

    /** Adds data dependencies. Read their results with {@link Deps#get(TaskHandle)}. */
    @Experimental
    public TaskHandle<T> reads(TaskHandle<?>... deps) {
        owner.checkOpenAndOwned(deps);
        dataDeps.addAll(List.of(deps));
        return this;
    }

    /** Replaces the trigger rule of this task. */
    @Experimental
    public TaskHandle<T> triggerRule(TriggerRule rule) {
        owner.checkOpenAndOwned();
        this.triggerRule = Objects.requireNonNull(rule, "rule cannot be null");
        return this;
    }

    /** Sets the predicate that decides whether the task runs once its trigger rule permits it. */
    @Experimental
    public TaskHandle<T> runIf(Predicate<Deps> predicate) {
        owner.checkOpenAndOwned();
        this.runIf = Objects.requireNonNull(predicate, "predicate cannot be null");
        return this;
    }

    String name() {
        return name;
    }

    String taskId() {
        return taskId;
    }

    /** Returns the operation ID the task runs under. */
    String operationId() {
        return OperationIdGenerator.hashOperationId(taskId);
    }

    /** Starts the native operation of this task under its logical task ID. Internal. */
    DurableFuture<T> start(DurableContextImpl context, Deps deps) {
        return starter.start(context, taskId, deps);
    }

    DagContext owner() {
        return owner;
    }

    Set<TaskHandle<?>> dependencies() {
        var all = new LinkedHashSet<TaskHandle<?>>(dataDeps);
        all.addAll(orderingDeps);
        return all;
    }
}
