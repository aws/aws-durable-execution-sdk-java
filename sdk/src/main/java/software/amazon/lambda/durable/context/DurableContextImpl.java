// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import com.amazonaws.services.lambda.runtime.Context;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import software.amazon.lambda.durable.DurableCallbackFuture;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.DurableFuture;
import software.amazon.lambda.durable.ParallelDurableFuture;
import software.amazon.lambda.durable.StepContext;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.annotations.Experimental;
import software.amazon.lambda.durable.config.CallbackConfig;
import software.amazon.lambda.durable.config.DagConfig;
import software.amazon.lambda.durable.config.InvokeConfig;
import software.amazon.lambda.durable.config.MapConfig;
import software.amazon.lambda.durable.config.ParallelConfig;
import software.amazon.lambda.durable.config.RunInChildContextConfig;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.WaitForCallbackConfig;
import software.amazon.lambda.durable.config.WaitForConditionConfig;
import software.amazon.lambda.durable.config.WithRetryConfig;
import software.amazon.lambda.durable.exception.DagRegistrationClosedException;
import software.amazon.lambda.durable.exception.UnrecoverableDurableExecutionException;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.OperationIdGenerator;
import software.amazon.lambda.durable.execution.SuspendExecutionException;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.model.MapResult;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.model.OperationSubType;
import software.amazon.lambda.durable.model.WaitForConditionResult;
import software.amazon.lambda.durable.operation.CallbackOperation;
import software.amazon.lambda.durable.operation.ChildContextOperation;
import software.amazon.lambda.durable.operation.InvokeOperation;
import software.amazon.lambda.durable.operation.MapOperation;
import software.amazon.lambda.durable.operation.ParallelOperation;
import software.amazon.lambda.durable.operation.StepOperation;
import software.amazon.lambda.durable.operation.WaitForConditionOperation;
import software.amazon.lambda.durable.operation.WaitOperation;
import software.amazon.lambda.durable.retry.RetryDecision;
import software.amazon.lambda.durable.util.ParameterValidator;

/**
 * User-facing API for defining durable operations within a workflow.
 *
 * <p>Provides methods for creating steps, waits, chained invokes, callbacks, and child contexts. Each method creates a
 * checkpoint-backed operation that survives Lambda interruptions.
 */
public class DurableContextImpl extends BaseContextImpl implements DurableContext {
    private static final String WAIT_FOR_CALLBACK_CALLBACK_SUFFIX = "-callback";
    private static final String WAIT_FOR_CALLBACK_SUBMITTER_SUFFIX = "-submitter";
    private static final int MAX_WAIT_FOR_CALLBACK_NAME_LENGTH = ParameterValidator.MAX_OPERATION_NAME_LENGTH
            - Math.max(WAIT_FOR_CALLBACK_CALLBACK_SUFFIX.length(), WAIT_FOR_CALLBACK_SUBMITTER_SUFFIX.length());
    private final OperationIdGenerator operationIdGenerator;
    private final DurableContextImpl parentContext;
    private final boolean isVirtual;
    private final String logicalContextId;
    private boolean isReplaying;

    /** Shared initialization — sets all fields. */
    private DurableContextImpl(
            ExecutionManager executionManager,
            DurableConfig durableConfig,
            Context lambdaContext,
            String contextId,
            String contextName,
            boolean isVirtual,
            DurableContextImpl parentContext) {
        this(
                executionManager,
                durableConfig,
                lambdaContext,
                contextId,
                contextName,
                isVirtual,
                parentContext,
                contextId);
    }

    /**
     * Shared initialization — sets all fields.
     *
     * @param contextId the hashed operation ID of the context operation, or null for the root context
     * @param logicalContextId the un-hashed logical ID of the context operation, or null for the root context
     */
    private DurableContextImpl(
            ExecutionManager executionManager,
            DurableConfig durableConfig,
            Context lambdaContext,
            String contextId,
            String contextName,
            boolean isVirtual,
            DurableContextImpl parentContext,
            String logicalContextId) {
        super(executionManager, durableConfig, lambdaContext, contextId, contextName, ThreadType.CONTEXT);
        operationIdGenerator = new OperationIdGenerator(contextId, logicalContextId);
        this.parentContext = parentContext;
        this.isVirtual = isVirtual;
        this.logicalContextId = logicalContextId;
        this.isReplaying = executionManager.hasOperationsForContext(contextId);
    }

    /**
     * Creates a root context (contextId = null)
     *
     * <p>The context itself always has a null contextId (making it a root context).
     *
     * @param executionManager the execution manager
     * @param durableConfig the durable configuration
     * @param lambdaContext the Lambda context
     * @return a new root DurableContext
     */
    public static DurableContextImpl createRootContext(
            ExecutionManager executionManager, DurableConfig durableConfig, Context lambdaContext) {
        return new DurableContextImpl(executionManager, durableConfig, lambdaContext, null, null, false, null);
    }

    /**
     * Creates a child context.
     *
     * @param childContextId the child context's ID (the CONTEXT operation's operation ID)
     * @param childContextName the name of the child context
     * @param isVirtual whether the context is virtual
     * @return a new DurableContext for the child context
     */
    public DurableContextImpl createChildContext(String childContextId, String childContextName, boolean isVirtual) {
        return createChildContext(childContextId, null, childContextName, isVirtual);
    }

    /**
     * Creates a child context with its logical, pre-hash operation ID.
     *
     * @param childContextId the child context's ID (the CONTEXT operation's operation ID)
     * @param logicalContextId the un-hashed logical ID of the child context operation
     * @param childContextName the name of the child context
     * @param isVirtual whether the context is virtual
     * @return a new DurableContext for the child context
     */
    @Experimental
    public DurableContextImpl createChildContext(
            String childContextId, String logicalContextId, String childContextName, boolean isVirtual) {
        return new DurableContextImpl(
                getExecutionManager(),
                getDurableConfig(),
                getLambdaContext(),
                childContextId,
                childContextName,
                isVirtual,
                this,
                logicalContextId);
    }

    /**
     * Returns the un-hashed logical ID of the operation that owns this context. Null for the root context.
     *
     * @return the logical context ID
     */
    String getLogicalContextId() {
        return logicalContextId;
    }

    /**
     * Creates a step context for executing step operations.
     *
     * @param stepOperationId the ID of the step operation (used for thread registration)
     * @param stepOperationName the name of the step operation
     * @param attempt the current retry attempt number (1-based)
     * @return a new StepContext instance
     */
    public StepContextImpl createStepContext(String stepOperationId, String stepOperationName, int attempt) {
        return new StepContextImpl(
                getExecutionManager(),
                getDurableConfig(),
                getLambdaContext(),
                stepOperationId,
                stepOperationName,
                attempt);
    }

    @Override
    public <T> DurableFuture<T> stepAsync(
            String name, TypeToken<T> resultType, Function<StepContext, T> func, StepConfig config) {
        return stepAsync(name, resultType, func, config, null);
    }

    /**
     * Runs a step under a caller-supplied operation ID. The ID is hashed with the SDK's normal operation-ID hash and
     * does not advance this context's operation counter. Package-private: this is the internal explicit-ID path used by
     * higher-level orchestration.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the operation name
     * @param resultType the result type
     * @param func the step function
     * @param config the step configuration
     * @return a future for the step result
     * @param <T> the result type
     */
    <T> DurableFuture<T> stepAsyncWithExplicitId(
            String explicitOperationId,
            String name,
            TypeToken<T> resultType,
            Function<StepContext, T> func,
            StepConfig config) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return stepAsync(name, resultType, func, config, explicitOperationId);
    }

    private <T> DurableFuture<T> stepAsync(
            String name,
            TypeToken<T> resultType,
            Function<StepContext, T> func,
            StepConfig config,
            String explicitOperationId) {
        Objects.requireNonNull(config, "config cannot be null");
        Objects.requireNonNull(resultType, "resultType cannot be null");
        ParameterValidator.validateOperationName(name);

        if (config.serDes() == null) {
            config = config.toBuilder().serDes(getDurableConfig().getSerDes()).build();
        }
        var operationId = operationIdFor(explicitOperationId);

        // Create and start step operation with TypeToken
        var operation = new StepOperation<>(
                OperationIdentifier.of(operationId, name, OperationSubType.STEP), func, resultType, config, this);

        operation.execute(); // Start the step (returns immediately)

        return operation;
    }

    @Override
    public DurableFuture<Void> waitAsync(String name, Duration duration) {
        return waitAsync(name, duration, null);
    }

    /**
     * Runs a wait under a caller-supplied operation ID. The ID is hashed with the SDK's normal operation-ID hash and
     * does not advance this context's operation counter.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the operation name
     * @param duration the wait duration
     * @return a future for the wait
     */
    DurableFuture<Void> waitAsyncWithExplicitId(String explicitOperationId, String name, Duration duration) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return waitAsync(name, duration, explicitOperationId);
    }

    private DurableFuture<Void> waitAsync(String name, Duration duration, String explicitOperationId) {
        ParameterValidator.validateDuration(duration, "Wait duration");
        ParameterValidator.validateOperationName(name);

        var operationId = operationIdFor(explicitOperationId);

        // Create and start wait operation
        var operation =
                new WaitOperation(OperationIdentifier.of(operationId, name, OperationSubType.WAIT), duration, this);

        operation.execute(); // Checkpoint the wait
        return operation;
    }

    @Override
    public <T, U> DurableFuture<T> invokeAsync(
            String name, String functionName, U payload, TypeToken<T> resultType, InvokeConfig config) {
        return invokeAsync(name, functionName, payload, resultType, config, null);
    }

    /**
     * Runs a chained invoke under a caller-supplied operation ID. The ID is hashed with the SDK's normal operation-ID
     * hash and does not advance this context's operation counter.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the operation name
     * @param functionName the function to invoke
     * @param payload the invoke payload
     * @param resultType the result type
     * @param config the invoke configuration
     * @param <T> the result type
     * @param <U> the payload type
     * @return a future for the invoke result
     */
    <T, U> DurableFuture<T> invokeAsyncWithExplicitId(
            String explicitOperationId,
            String name,
            String functionName,
            U payload,
            TypeToken<T> resultType,
            InvokeConfig config) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return invokeAsync(name, functionName, payload, resultType, config, explicitOperationId);
    }

    private <T, U> DurableFuture<T> invokeAsync(
            String name,
            String functionName,
            U payload,
            TypeToken<T> resultType,
            InvokeConfig config,
            String explicitOperationId) {
        Objects.requireNonNull(config, "config cannot be null");
        Objects.requireNonNull(resultType, "resultType cannot be null");
        ParameterValidator.validateOperationName(name);

        if (config.serDes() == null) {
            config = config.toBuilder().serDes(getDurableConfig().getSerDes()).build();
        }
        if (config.payloadSerDes() == null) {
            config = config.toBuilder()
                    .payloadSerDes(getDurableConfig().getSerDes())
                    .build();
        }
        var operationId = operationIdFor(explicitOperationId);

        // Create and start invoke operation
        var operation = new InvokeOperation<>(
                OperationIdentifier.of(operationId, name, OperationSubType.CHAINED_INVOKE),
                functionName,
                payload,
                resultType,
                config,
                this);

        operation.execute(); // checkpoint the invoke operation
        return operation; // Block (will throw SuspendExecutionException if needed)
    }

    @Override
    public <T> DurableCallbackFuture<T> createCallback(String name, TypeToken<T> resultType, CallbackConfig config) {
        ParameterValidator.validateOperationName(name);
        if (config.serDes() == null) {
            config = config.toBuilder().serDes(getDurableConfig().getSerDes()).build();
        }
        var operationId = nextOperationId();

        var operation = new CallbackOperation<>(
                OperationIdentifier.of(operationId, name, OperationSubType.CALLBACK), resultType, config, this);
        operation.execute();

        return operation;
    }

    /**
     * Runs a function in a child context, blocking until it completes.
     *
     * <p>Child contexts provide isolated operation ID namespaces, allowing nested workflows to be composed without ID
     * collisions. On replay, the child context's operations are replayed independently.
     *
     * @param name the operation name within this context
     * @param resultType the result class for deserialization
     * @param func the function to execute, receiving a child {@link DurableContext}
     * @param config the configuration for the child context
     * @return the DurableFuture wrapping the child context result
     */
    @Override
    public <T> DurableFuture<T> runInChildContextAsync(
            String name, TypeToken<T> resultType, Function<DurableContext, T> func, RunInChildContextConfig config) {
        return runInChildContextAsync(name, resultType, func, config, OperationSubType.RUN_IN_CHILD_CONTEXT, null);
    }

    /**
     * Runs a child context under a caller-supplied operation ID. The ID is hashed with the SDK's normal operation-ID
     * hash and does not advance this context's operation counter.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the operation name within this context
     * @param resultType the result class for deserialization
     * @param func the function to execute, receiving a child {@link DurableContext}
     * @param config the configuration for the child context
     * @param <T> the result type
     * @return a future for the child context result
     */
    <T> DurableFuture<T> runInChildContextAsyncWithExplicitId(
            String explicitOperationId,
            String name,
            TypeToken<T> resultType,
            Function<DurableContext, T> func,
            RunInChildContextConfig config) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return runInChildContextAsync(
                name, resultType, func, config, OperationSubType.RUN_IN_CHILD_CONTEXT, explicitOperationId);
    }

    private <T> DurableFuture<T> runInChildContextAsync(
            String name,
            TypeToken<T> resultType,
            Function<DurableContext, T> func,
            RunInChildContextConfig config,
            OperationSubType subType) {
        return runInChildContextAsync(name, resultType, func, config, subType, null);
    }

    private <T> DurableFuture<T> runInChildContextAsync(
            String name,
            TypeToken<T> resultType,
            Function<DurableContext, T> func,
            RunInChildContextConfig config,
            OperationSubType subType,
            String explicitOperationId) {
        Objects.requireNonNull(resultType, "resultType cannot be null");
        Objects.requireNonNull(config, "RunInChildContextConfig cannot be null");
        ParameterValidator.validateOperationName(name);

        if (config.serDes() == null) {
            config = config.toBuilder().serDes(getDurableConfig().getSerDes()).build();
        }

        // The native ID keeps its hashed-prefix form. The logical ID uses the logical context prefix.
        var operationIds = operationIdsFor(explicitOperationId);

        var operation = new ChildContextOperation<>(
                OperationIdentifier.of(operationIds.operationId(), name, subType),
                func,
                resultType,
                config,
                this,
                null,
                operationIds.logicalOperationId());

        operation.execute();
        return operation;
    }

    @Override
    public <I, O> DurableFuture<MapResult<O>> mapAsync(
            String name, Collection<I> items, TypeToken<O> resultType, MapFunction<I, O> function, MapConfig config) {
        return mapAsync(name, items, resultType, function, config, null);
    }

    /**
     * Runs a map operation under a caller-supplied operation ID. Only the map container takes the supplied ID. Item IDs
     * keep their native counter-based form inside the container.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the map operation name
     * @param items the items to process
     * @param resultType the result type per item
     * @param function the map function
     * @param config the map configuration
     * @param <I> the item type
     * @param <O> the result type per item
     * @return a future for the map result
     */
    <I, O> DurableFuture<MapResult<O>> mapAsyncWithExplicitId(
            String explicitOperationId,
            String name,
            Collection<I> items,
            TypeToken<O> resultType,
            MapFunction<I, O> function,
            MapConfig config) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return mapAsync(name, items, resultType, function, config, explicitOperationId);
    }

    private <I, O> DurableFuture<MapResult<O>> mapAsync(
            String name,
            Collection<I> items,
            TypeToken<O> resultType,
            MapFunction<I, O> function,
            MapConfig config,
            String explicitOperationId) {
        Objects.requireNonNull(items, "items cannot be null");
        Objects.requireNonNull(function, "function cannot be null");
        Objects.requireNonNull(resultType, "resultType cannot be null");
        Objects.requireNonNull(config, "config cannot be null");
        ParameterValidator.validateOperationName(name);
        ParameterValidator.validateOrderedCollection(items);

        if (config.serDes() == null) {
            config = config.toBuilder().serDes(getDurableConfig().getSerDes()).build();
        }

        // Convert to List for deterministic index-based access
        var itemList = List.copyOf(items);
        var iterationNames = MapOperation.resolveIterationNames(name, itemList, config);
        var operationIds = operationIdsFor(explicitOperationId);

        var operation = new MapOperation<>(
                OperationIdentifier.of(operationIds.operationId(), name, OperationSubType.MAP),
                itemList,
                function,
                resultType,
                config,
                iterationNames,
                this,
                operationIds.logicalOperationId());
        operation.execute();
        return operation;
    }

    @Override
    public ParallelDurableFuture parallel(String name, ParallelConfig config) {
        return parallel(name, config, null);
    }

    /**
     * Runs a parallel operation under a caller-supplied operation ID. Only the parallel container takes the supplied
     * ID. Branch IDs keep their native counter-based form inside the container.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the parallel operation name
     * @param config the parallel configuration
     * @return a future for adding branches and reading the aggregate result
     */
    ParallelDurableFuture parallelWithExplicitId(String explicitOperationId, String name, ParallelConfig config) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return parallel(name, config, explicitOperationId);
    }

    private ParallelDurableFuture parallel(String name, ParallelConfig config, String explicitOperationId) {
        Objects.requireNonNull(config, "config cannot be null");
        var operationIds = operationIdsFor(explicitOperationId);

        var parallelOp = new ParallelOperation(
                OperationIdentifier.of(operationIds.operationId(), name, OperationSubType.PARALLEL),
                getDurableConfig().getSerDes(),
                this,
                config,
                operationIds.logicalOperationId());

        parallelOp.execute();

        return parallelOp;
    }

    @Override
    public <T> DurableFuture<T> waitForCallbackAsync(
            String name,
            TypeToken<T> resultType,
            BiConsumer<String, StepContext> func,
            WaitForCallbackConfig waitForCallbackConfig) {
        return waitForCallbackAsync(name, resultType, func, waitForCallbackConfig, null);
    }

    /**
     * Runs a callback task under a caller-supplied operation ID. The native wait-for-callback child context takes the
     * supplied ID. Its callback and submitter operations keep their native shape and counter IDs.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the task name
     * @param resultType the callback result type
     * @param func the submitter function, receiving the callback ID
     * @param waitForCallbackConfig the callback configuration
     * @param <T> the callback result type
     * @return a future for the callback result
     */
    <T> DurableFuture<T> waitForCallbackAsyncWithExplicitId(
            String explicitOperationId,
            String name,
            TypeToken<T> resultType,
            BiConsumer<String, StepContext> func,
            WaitForCallbackConfig waitForCallbackConfig) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return waitForCallbackAsync(name, resultType, func, waitForCallbackConfig, explicitOperationId);
    }

    private <T> DurableFuture<T> waitForCallbackAsync(
            String name,
            TypeToken<T> resultType,
            BiConsumer<String, StepContext> func,
            WaitForCallbackConfig waitForCallbackConfig,
            String explicitOperationId) {
        Objects.requireNonNull(resultType, "resultType cannot be null");
        Objects.requireNonNull(waitForCallbackConfig, "waitForCallbackConfig cannot be null");
        // waitForCallback adds a suffix for the callback operation name and the submitter operation name so the length
        // restriction of waitForCallback name is different from the other operations.
        ParameterValidator.validateOperationName(name, MAX_WAIT_FOR_CALLBACK_NAME_LENGTH);

        var finalWaitForCallbackConfig = waitForCallbackConfig.stepConfig().serDes() == null
                ? waitForCallbackConfig.toBuilder()
                        .stepConfig(waitForCallbackConfig.stepConfig().toBuilder()
                                .serDes(getDurableConfig().getSerDes())
                                .build())
                        .build()
                : waitForCallbackConfig;
        var childContextConfig = RunInChildContextConfig.builder()
                .serDes(finalWaitForCallbackConfig.stepConfig().serDes())
                .build();

        return runInChildContextAsync(
                name,
                resultType,
                childCtx -> runWaitForCallback(childCtx, name, resultType, func, finalWaitForCallbackConfig),
                childContextConfig,
                OperationSubType.WAIT_FOR_CALLBACK,
                explicitOperationId);
    }

    private <T> T runWaitForCallback(
            DurableContext childCtx,
            String name,
            TypeToken<T> resultType,
            BiConsumer<String, StepContext> func,
            WaitForCallbackConfig config) {
        var callback =
                childCtx.createCallback(name + WAIT_FOR_CALLBACK_CALLBACK_SUFFIX, resultType, config.callbackConfig());
        childCtx.step(
                name + WAIT_FOR_CALLBACK_SUBMITTER_SUFFIX,
                Void.class,
                stepCtx -> {
                    func.accept(callback.callbackId(), stepCtx);
                    return null;
                },
                config.stepConfig());
        return callback.get();
    }

    @Override
    public <T> DurableFuture<T> waitForConditionAsync(
            String name,
            TypeToken<T> resultType,
            BiFunction<T, StepContext, WaitForConditionResult<T>> checkFunc,
            WaitForConditionConfig<T> config) {
        return waitForConditionAsync(name, resultType, checkFunc, config, null);
    }

    /**
     * Runs a wait-for-condition operation under a caller-supplied operation ID. The ID is hashed with the SDK's normal
     * operation-ID hash and does not advance this context's operation counter.
     *
     * @param explicitOperationId the logical operation ID supplied by the caller
     * @param name the operation name
     * @param resultType the result type
     * @param checkFunc the condition check function
     * @param config the wait-for-condition configuration
     * @param <T> the result type
     * @return a future for the condition result
     */
    <T> DurableFuture<T> waitForConditionAsyncWithExplicitId(
            String explicitOperationId,
            String name,
            TypeToken<T> resultType,
            BiFunction<T, StepContext, WaitForConditionResult<T>> checkFunc,
            WaitForConditionConfig<T> config) {
        Objects.requireNonNull(explicitOperationId, "explicitOperationId cannot be null");
        return waitForConditionAsync(name, resultType, checkFunc, config, explicitOperationId);
    }

    private <T> DurableFuture<T> waitForConditionAsync(
            String name,
            TypeToken<T> resultType,
            BiFunction<T, StepContext, WaitForConditionResult<T>> checkFunc,
            WaitForConditionConfig<T> config,
            String explicitOperationId) {
        Objects.requireNonNull(config, "config cannot be null");
        Objects.requireNonNull(resultType, "resultType cannot be null");
        Objects.requireNonNull(checkFunc, "checkFunc cannot be null");
        ParameterValidator.validateOperationName(name);

        if (config.serDes() == null) {
            config = config.toBuilder().serDes(getDurableConfig().getSerDes()).build();
        }
        var operationId = operationIdFor(explicitOperationId);

        var operation = new WaitForConditionOperation<>(
                OperationIdentifier.of(operationId, name, OperationSubType.WAIT_FOR_CONDITION),
                checkFunc,
                resultType,
                config,
                this);

        operation.execute();

        return operation;
    }

    // =============== withRetry ================

    private static final Duration DEFAULT_BACKOFF_DELAY = Duration.ofSeconds(1);
    private static final String BACKOFF_SUFFIX = "-backoff-";
    private static final String ANONYMOUS_CHILD_CONTEXT_NAME = "retry";
    private static final String ANONYMOUS_BACKOFF_PREFIX = "retry-backoff-";

    @Override
    @SuppressWarnings("unchecked")
    public <T> DurableFuture<T> withRetryAsync(
            String name, BiFunction<Integer, DurableContext, T> operation, WithRetryConfig config) {
        Objects.requireNonNull(operation, "operation cannot be null");
        Objects.requireNonNull(config, "config cannot be null");

        var childContextName = name != null ? name : ANONYMOUS_CHILD_CONTEXT_NAME;

        return (DurableFuture<T>) runInChildContextAsync(
                childContextName,
                new TypeToken<Object>() {},
                childCtx -> executeRetryLoop(childCtx, name, operation, config),
                RunInChildContextConfig.builder()
                        .isVirtual(!config.wrapInChildContext())
                        .build(),
                OperationSubType.WITH_RETRY);
    }

    /**
     * Core retry loop. Replay-safe because every side-effect is a durable operation: the user's operation calls durable
     * primitives, and backoff uses {@code context.wait()}.
     *
     * <p>{@link SuspendExecutionException} and {@link UnrecoverableDurableExecutionException} are never retried — they
     * are internal SDK control flow signals that must propagate immediately.
     */
    private static <T> T executeRetryLoop(
            DurableContext context,
            String name,
            BiFunction<Integer, DurableContext, T> operation,
            WithRetryConfig config) {
        var attempt = 1;
        while (true) {
            try {
                return operation.apply(attempt, context);
            } catch (SuspendExecutionException | UnrecoverableDurableExecutionException e) {
                // Internal SDK control flow — never retry, always propagate
                throw e;
            } catch (Exception e) {
                RetryDecision decision = config.retryStrategy().makeRetryDecision(e, attempt);
                if (!decision.shouldRetry()) {
                    throw e;
                }

                var delay = decision.delay().isZero() ? DEFAULT_BACKOFF_DELAY : decision.delay();
                var waitName = name != null ? name + BACKOFF_SUFFIX + attempt : ANONYMOUS_BACKOFF_PREFIX + attempt;
                context.wait(waitName, delay);
                attempt++;
            }
        }
    }

    // =============== accessors ================
    /**
     * Get the next operationId. Returns a globally unique operation ID by hashing a sequential operation counter. For
     * root contexts, the counter value is hashed directly (e.g. "1", "2", "3"). For child contexts, the values are
     * prefixed with the parent hashed contextId (e.g. "<hash>-1", "<hash>-2" inside parent context <hash>). This
     * matches the Python SDK's stepPrefix convention and prevents ID collisions in checkpoint batches.
     */
    private String nextOperationId() {
        return operationIdGenerator.nextOperationId();
    }

    /**
     * Runs a DAG as a child context with sub-type {@code Dag}. The DAG body registers its tasks, and the registration
     * is validated. No task runs yet, so the call then fails. Not part of {@link DurableContext}: the DAG API is
     * experimental and unexported.
     *
     * <p>Inside {@code register} and inside a task, use only the DAG context {@code d} and the context that the task
     * receives. An operation on an outer context is a developer error. The SDK does not check it.
     *
     * <p>Do not keep the DAG context or a task handle for registration after {@code register} returns. A task method or
     * a chainable handle method called after that throws {@link DagRegistrationClosedException}.
     *
     * <p>Do not catch errors from DAG task methods inside {@code register}. A caught registration error leaves the DAG
     * in a state the SDK does not check.
     *
     * <p>An exception that {@code register} throws reaches the caller as it does from {@code runInChildContext}: the
     * SDK rethrows the original exception when it can rebuild it, and otherwise throws
     * {@link software.amazon.lambda.durable.exception.ChildContextFailedException}. A DAG registration error keeps its
     * own type.
     *
     * @param name the DAG name
     * @param register the registration callback
     */
    @Experimental
    void dag(String name, Consumer<DagContext> register) {
        dag(name, register, DagConfig.builder().build());
    }

    /**
     * Runs a DAG as a child context with sub-type {@code Dag}. The DAG body registers its tasks, and the registration
     * is validated. No task runs yet, so the call then fails. Not part of {@link DurableContext}: the DAG API is
     * experimental and unexported.
     *
     * <p>Inside {@code register} and inside a task, use only the DAG context {@code d} and the context that the task
     * receives. An operation on an outer context is a developer error. The SDK does not check it.
     *
     * <p>Do not keep the DAG context or a task handle for registration after {@code register} returns. A task method or
     * a chainable handle method called after that throws {@link DagRegistrationClosedException}.
     *
     * <p>Do not catch errors from DAG task methods inside {@code register}. A caught registration error leaves the DAG
     * in a state the SDK does not check.
     *
     * <p>An exception that {@code register} throws reaches the caller as it does from {@code runInChildContext}: the
     * SDK rethrows the original exception when it can rebuild it, and otherwise throws
     * {@link software.amazon.lambda.durable.exception.ChildContextFailedException}. A DAG registration error keeps its
     * own type.
     *
     * @param name the DAG name
     * @param register the registration callback
     * @param config the DAG configuration
     */
    @Experimental
    void dag(String name, Consumer<DagContext> register, DagConfig config) {
        Objects.requireNonNull(register, "register cannot be null");
        Objects.requireNonNull(config, "config cannot be null");
        runInChildContextAsync(
                        name,
                        TypeToken.get(Void.class),
                        child -> registerDag(
                                name,
                                ((DurableContextImpl) child).getLogicalContextId(),
                                child.getContextId(),
                                register),
                        RunInChildContextConfig.builder().build(),
                        OperationSubType.DAG,
                        null)
                .get();
    }

    private Void registerDag(String name, String logicalDagId, String dagOperationId, Consumer<DagContext> register) {
        var dagContext = new DagContext(logicalDagId, dagOperationId, name);
        try {
            register.accept(dagContext);
        } finally {
            dagContext.close();
        }
        dagContext.validateAcyclic();
        throw new UnsupportedOperationException("DAG execution is not implemented");
    }

    /**
     * Returns the operation ID for a call. A normal call takes the next counter ID. An explicit-ID call hashes the
     * supplied logical ID with the same entity-ID hash as counter IDs and does not touch the counter.
     *
     * <p>Replay-mode handling in this SDK is keyed by operation-ID lookup, not by peeking the next counter ID. The
     * explicit path therefore needs no separate replay-mode guard: {@code BaseDurableOperation.execute()} resolves the
     * supplied ID against the checkpoint log exactly as it does for a counter ID.
     */
    private String operationIdFor(String explicitOperationId) {
        return operationIdsFor(explicitOperationId).operationId();
    }

    private OperationIdGenerator.OperationIds operationIdsFor(String explicitOperationId) {
        if (explicitOperationId != null) {
            return new OperationIdGenerator.OperationIds(
                    OperationIdGenerator.hashOperationId(explicitOperationId), explicitOperationId);
        }
        return operationIdGenerator.nextOperationIds();
    }

    /** Returns whether this context is currently in replay mode. */
    @Override
    public boolean isReplaying() {
        return isReplaying;
    }

    /**
     * Transitions this context from replay to execution mode. Called when the first un-cached operation is encountered.
     */
    public void setExecutionMode() {
        this.isReplaying = false;
    }

    /**
     * Get the parent context ID for its child operations, which always points to a non-virtual context
     *
     * @return the parent of this context if virtual, otherwise this context id
     */
    public String getParentId() {
        return isVirtual ? parentContext.getParentId() : getContextId();
    }
}
