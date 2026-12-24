// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.annotations.Experimental;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.exception.DagCycleException;
import software.amazon.lambda.durable.exception.DagDuplicateTaskException;
import software.amazon.lambda.durable.exception.DagForeignDependencyException;
import software.amazon.lambda.durable.exception.DagInvalidTaskNameException;
import software.amazon.lambda.durable.exception.DagRegistrationClosedException;
import software.amazon.lambda.durable.model.OperationSubType;

/**
 * The context that a DAG registration callback receives. It registers the tasks of one DAG.
 *
 * <p>Inside {@code register} and inside a task, use only the DAG context {@code d} and the context that the task
 * receives. An operation on an outer context is a developer error. The SDK does not check it.
 *
 * <p>Do not keep the DAG context or a task handle for registration after {@code register} returns. A task method or a
 * chainable handle method called after that throws {@link DagRegistrationClosedException}.
 *
 * <p>A task name has only {@code A-Z}, {@code a-z}, {@code 0-9} and {@code _}. Map a name built from an ID such as a
 * UUID or an ARN to those characters, and make sure two IDs do not map to one name.
 *
 * <p>Do not catch errors from DAG task methods inside {@code register}. A caught registration error leaves the DAG in a
 * state the SDK does not check.
 */
@Experimental
public final class DagContext {
    private static final Pattern TASK_NAME = Pattern.compile("^[a-zA-Z0-9_]{1,100}$");
    private static final String TASK_ID_MARKER = "DAG_NODE_T_";

    private final String logicalDagId;
    private final Operation dagOperation;
    private final Map<String, TaskHandle<?>> tasks = new LinkedHashMap<>();
    private volatile boolean closed;

    DagContext(String logicalDagId, String dagName) {
        this(logicalDagId, logicalDagId, dagName);
    }

    DagContext(String logicalDagId, String dagOperationId, String dagName) {
        this.logicalDagId = logicalDagId;
        this.dagOperation = Operation.builder()
                .id(dagOperationId)
                .name(dagName)
                .type(OperationType.CONTEXT)
                .subType(OperationSubType.DAG.getValue())
                .status(OperationStatus.FAILED)
                .build();
    }

    /**
     * Registers a step task.
     *
     * @param name the task and step name
     * @param resultType the result class
     * @param fn the step function, receiving the resolved dependencies first
     * @param <T> the result type
     * @return the handle of the task
     */
    @Experimental
    public <T> TaskHandle<T> step(String name, Class<T> resultType, StepTaskFunction<T> fn) {
        return step(name, TypeToken.get(resultType), fn, StepConfig.builder().build());
    }

    /** Registers a step task with a step configuration. */
    @Experimental
    public <T> TaskHandle<T> step(String name, Class<T> resultType, StepTaskFunction<T> fn, StepConfig config) {
        return step(name, TypeToken.get(resultType), fn, config);
    }

    /** Registers a step task with a generic result type. */
    @Experimental
    public <T> TaskHandle<T> step(String name, TypeToken<T> resultType, StepTaskFunction<T> fn) {
        return step(name, resultType, fn, StepConfig.builder().build());
    }

    /** Registers a step task with a generic result type and a step configuration. */
    @Experimental
    public <T> TaskHandle<T> step(String name, TypeToken<T> resultType, StepTaskFunction<T> fn, StepConfig config) {
        Objects.requireNonNull(fn, "fn cannot be null");
        return task(
                name,
                (context, taskId, deps) -> context.stepAsyncWithExplicitId(
                        taskId, name, resultType, stepContext -> fn.apply(deps, stepContext), config));
    }

    /** The one internal registration path. Every public task method calls it. */
    <T> TaskHandle<T> task(String name, TaskStarter<T> starter) {
        checkOpenAndOwned();
        validateName(name);
        if (tasks.containsKey(name)) {
            throw new DagDuplicateTaskException(dagOperation, "Duplicate DAG task name: " + name);
        }
        var handle = new TaskHandle<>(this, name, logicalDagId + "-" + TASK_ID_MARKER + name, starter);
        tasks.put(name, handle);
        return handle;
    }

    void checkOpenAndOwned(TaskHandle<?>... deps) {
        if (closed) {
            throw new DagRegistrationClosedException(
                    dagOperation, "DAG registration is closed. Register tasks only inside the registration callback.");
        }
        for (var dep : deps) {
            if (dep.owner() != this) {
                throw new DagForeignDependencyException(
                        dagOperation, "Task '" + dep.name() + "' was not created by this DAG's registration");
            }
        }
    }

    private void validateName(String name) {
        if (name == null || !TASK_NAME.matcher(name).matches() || name.contains(TASK_ID_MARKER)) {
            throw new DagInvalidTaskNameException(
                    dagOperation,
                    "Invalid DAG task name '" + name + "'. A name has 1 to 100 characters from [a-zA-Z0-9_]"
                            + " and does not contain " + TASK_ID_MARKER);
        }
    }

    /** Closes registration. */
    void close() {
        closed = true;
    }

    /**
     * Throws {@link DagCycleException} when the dependencies of the registered tasks form a cycle.
     *
     * <p>The search uses an explicit stack. A recursive search would overflow the thread stack on a long, valid chain,
     * because registration sets no limit on the chain length. A task is {@code VISITING} while it is on the stack and
     * {@code DONE} after all of its dependencies are checked. A dependency that is already {@code DONE} is not expanded
     * again, so the search stays linear in the number of tasks and dependencies.
     */
    void validateAcyclic() {
        var state = new IdentityHashMap<TaskHandle<?>, Boolean>();
        for (var root : tasks.values()) {
            var stack = new ArrayDeque<Frame>();
            state.put(root, Boolean.FALSE);
            stack.push(new Frame(root));
            while (!stack.isEmpty()) {
                var frame = stack.peek();
                if (!frame.dependencies.hasNext()) {
                    state.put(frame.task, Boolean.TRUE);
                    stack.pop();
                    continue;
                }
                var dep = frame.dependencies.next();
                var depState = state.get(dep);
                if (depState == null) {
                    state.put(dep, Boolean.FALSE);
                    stack.push(new Frame(dep));
                } else if (!depState) {
                    throw new DagCycleException(dagOperation, "DAG dependency cycle through task '" + dep.name() + "'");
                }
            }
        }
    }

    /** One task on the explicit stack of {@link #validateAcyclic()}, with the dependencies left to check. */
    private static final class Frame {
        private final TaskHandle<?> task;
        private final Iterator<TaskHandle<?>> dependencies;

        private Frame(TaskHandle<?> task) {
            this.task = task;
            this.dependencies = task.dependencies().iterator();
        }
    }
}
