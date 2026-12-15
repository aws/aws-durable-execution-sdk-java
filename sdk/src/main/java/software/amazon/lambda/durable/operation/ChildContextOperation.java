// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.operation;

import static software.amazon.lambda.durable.execution.ExecutionManager.isTerminalStatus;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import software.amazon.awssdk.services.lambda.model.ContextDetails;
import software.amazon.awssdk.services.lambda.model.ContextOptions;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationAction;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.RunInChildContextConfig;
import software.amazon.lambda.durable.context.DurableContextImpl;
import software.amazon.lambda.durable.exception.CallbackFailedException;
import software.amazon.lambda.durable.exception.CallbackSubmitterException;
import software.amazon.lambda.durable.exception.CallbackTimeoutException;
import software.amazon.lambda.durable.exception.ChildContextFailedException;
import software.amazon.lambda.durable.exception.DurableOperationException;
import software.amazon.lambda.durable.exception.MapIterationFailedException;
import software.amazon.lambda.durable.exception.ParallelBranchFailedException;
import software.amazon.lambda.durable.exception.StepFailedException;
import software.amazon.lambda.durable.exception.StepInterruptedException;
import software.amazon.lambda.durable.exception.UnrecoverableDurableExecutionException;
import software.amazon.lambda.durable.execution.OperationIdGenerator;
import software.amazon.lambda.durable.execution.SuspendExecutionException;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.logging.DurableLogger;
import software.amazon.lambda.durable.model.DeserializedOperationResult;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.model.OperationSubType;
import software.amazon.lambda.durable.serde.SerDesContext;
import software.amazon.lambda.durable.util.ExceptionHelper;

/**
 * Manages the lifecycle of a child execution context.
 *
 * <p>A child context runs a user function in a separate thread with its own operation counter and checkpoint log.
 * Operations within the child context use the child's context ID as their parentId.
 *
 * <p>When created as part of a {@link ConcurrencyOperation} (e.g., parallel execution), the child notifies its parent
 * on completion via {@code onItemComplete()} BEFORE closing its own child context. It also skips checkpointing if the
 * parent operation has already succeeded.
 */
public class ChildContextOperation<T> extends SerializableDurableOperation<T> {

    private static final int LARGE_RESULT_THRESHOLD = 256 * 1024;

    /**
     * The serialized result of a child context, with its deserialized form when already available.
     *
     * <p>This is an internal value passed between the explicit-ID callback container and its inner wait-for-callback
     * context. It is not part of the public API.
     */
    private record SerializedChildContextResult(
            String serialized, Object deserialized, boolean hasDeserialized, SerDesContext resultContext) {}

    private final Function<DurableContext, ?> function;
    private final AtomicBoolean replayChildren = new AtomicBoolean(false);
    private final AtomicReference<DeserializedOperationResult<T>> cachedOperationResult = new AtomicReference<>(null);
    private String serializedChildResult;
    private Object deserializedChildResult;
    private boolean childResultCaptured;
    private SerDesContext wrappedResultContext;

    // child context for RunInChildContext
    public ChildContextOperation(
            OperationIdentifier operationIdentifier,
            Function<DurableContext, T> function,
            TypeToken<T> resultTypeToken,
            RunInChildContextConfig config,
            DurableContextImpl durableContext) {
        this(operationIdentifier, function, resultTypeToken, config, durableContext, null);
    }

    // child context for a ConcurrencyOperation branch
    public ChildContextOperation(
            OperationIdentifier operationIdentifier,
            Function<DurableContext, T> function,
            TypeToken<T> resultTypeToken,
            RunInChildContextConfig config,
            DurableContextImpl durableContext,
            ConcurrencyOperation<?> parentOperation) {
        super(
                operationIdentifier,
                resultTypeToken,
                config.serDes(),
                durableContext,
                parentOperation,
                config.isVirtual());
        this.function = function;
    }

    /** Starts the operation. */
    @Override
    protected void start() {
        // First execution: fire-and-forget START checkpoint, then run
        if (!isVirtual) {
            sendOperationUpdateAsync(OperationUpdate.builder().action(OperationAction.START));
        }
        executeChildContext();
    }

    /** Replays the operation. */
    @Override
    protected void replay(Operation existing) {
        switch (existing.status()) {
            case SUCCEEDED -> {
                if (existing.contextDetails() != null
                        && Boolean.TRUE.equals(existing.contextDetails().replayChildren())) {
                    // Large result: re-execute child context to reconstruct result
                    replayChildren.set(true);
                    executeChildContext();
                } else {
                    markAlreadyCompleted();
                }
            }
            case FAILED -> markAlreadyCompleted();
            case STARTED -> executeChildContext();
            default ->
                throw terminateExecutionWithIllegalDurableOperationException(
                        "Unexpected child context status: " + existing.status());
        }
    }

    private void executeChildContext() {
        // The operationId is already globally unique (prefixed by parent context path via
        // DurableContext.nextOperationId), so we use it directly as the contextId.
        // E.g., first level child context "hash(1)",
        //       second level child context "hash(hash(1)-2)",
        //       third level child context "hash(hash(hash(1)-2)-1)".
        var contextId = getOperationId();

        Runnable userHandler = () -> {
            // use a try-with-resources to
            // - add thread id/type to thread local when the step starts
            // - clear logger properties when the step finishes
            //
            // When this child is part of a ConcurrencyOperation (parentOperation != null),
            // we notify the parent BEFORE closing the child context. This ensures the parent
            // can trigger the next queued branch while the current child context is still valid.
            var childContext = getContext().createChildContext(contextId, getName(), isVirtual);
            DurableContextImpl.setCurrentContext(childContext);
            try (var ignored = DurableLogger.attachContext()) {
                try {
                    // Run the user function inside the plugin hook boundary (attempt is null for contexts)
                    // so a failure is reported through onUserFunctionEnd; checkpointing stays outside.
                    Object result = runUserFunction(null, () -> function.apply(childContext));

                    handleChildContextSuccess(result);
                } catch (Throwable e) {
                    handleChildContextFailure(e);
                }
            }
        };

        // Execute user provided child context code in user-configured executor
        runUserHandler(userHandler, ThreadType.CONTEXT);
    }

    private void handleChildContextSuccess(Object result) {
        if (isCallbackContainer() && result instanceof ChildContextOperation<?> innerOperation) {
            handleRawChildContextSuccess(innerOperation.serializedChildContextResult());
            return;
        }

        var serializedResult = serializeAndDeserializeResult(castResult(result));
        childResultCaptured = true;
        serializedChildResult = serializedResult.serialized();
        deserializedChildResult = serializedResult.deserialized();
        completeChildContext(serializedResult.deserialized(), serializedResult.serialized());
    }

    private void handleRawChildContextSuccess(SerializedChildContextResult serializedResult) {
        childResultCaptured = true;
        serializedChildResult = serializedResult.serialized();
        deserializedChildResult = serializedResult.deserialized();
        wrappedResultContext = serializedResult.resultContext();
        completeChildContextWithSerializedResult(serializedResult);
    }

    private boolean isCallbackContainer() {
        return getSubType() == OperationSubType.CALLBACK;
    }

    @SuppressWarnings("unchecked")
    private T castResult(Object result) {
        return (T) result;
    }

    private void completeChildContextWithSerializedResult(SerializedChildContextResult serializedResult) {
        if (shouldSkipCheckpoint()) {
            completeChildContext(deserializeRawResult(serializedResult), serializedResult.serialized());
            return;
        }

        var serialized = serializedResult.serialized();
        if (serialized == null || serialized.getBytes(StandardCharsets.UTF_8).length < LARGE_RESULT_THRESHOLD) {
            checkpointSuccess(null, serialized);
        } else {
            checkpointSuccess(deserializeRawResult(serializedResult), serialized);
        }
    }

    private void completeChildContext(T result, String serialized) {
        if (shouldSkipCheckpoint()) {
            // Skip checkpointing if
            // - parent ConcurrencyOperation has already completed, preventing race conditions where a child finishes
            //   after the parent has already completed.
            // - replaying a SUCCEEDED child with replayChildren=true — skip checkpointing.
            // - nestingType is FLAT
            // Mark the completableFuture completed so get() doesn't block waiting for a checkpoint response.
            cachedOperationResult.set(DeserializedOperationResult.succeeded(result));
            if (isVirtual) {
                fireOnOperationEnd(null, null, false);
            }
            markAlreadyCompleted();
        } else {
            checkpointSuccess(result, serialized);
        }
    }

    private boolean shouldSkipCheckpoint() {
        return replayChildren.get() || isVirtual || parentOperation != null && parentOperation.isOperationCompleted();
    }

    @SuppressWarnings("unchecked")
    private T deserializeRawResult(SerializedChildContextResult serializedResult) {
        return serializedResult.hasDeserialized()
                ? (T) serializedResult.deserialized()
                : deserializeResult(serializedResult.serialized(), serializedResult.resultContext());
    }

    private void checkpointSuccess(T result, String serialized) {
        if (serialized == null || serialized.getBytes(StandardCharsets.UTF_8).length < LARGE_RESULT_THRESHOLD) {
            sendOperationUpdate(
                    OperationUpdate.builder().action(OperationAction.SUCCEED).payload(serialized));
        } else {
            // Large result: checkpoint with empty payload + ReplayChildren flag.
            // Store the result so get() can return it directly without deserializing the empty payload.
            cachedOperationResult.set(DeserializedOperationResult.succeeded(result));
            sendOperationUpdate(OperationUpdate.builder()
                    .action(OperationAction.SUCCEED)
                    .payload("")
                    .contextOptions(
                            ContextOptions.builder().replayChildren(true).build()));
        }
    }

    private void handleChildContextFailure(Throwable exception) {
        executionManager.rethrowPluginFatalIfPresent();
        exception = ExceptionHelper.unwrapCompletableFuture(exception);
        if (exception instanceof SuspendExecutionException suspendExecutionException) {
            // Rethrow Error immediately — do not checkpoint
            throw suspendExecutionException;
        }
        if (exception instanceof UnrecoverableDurableExecutionException unrecoverableDurableExecutionException) {
            // terminate the execution and throw the exception if it's not recoverable
            throw terminateExecution(unrecoverableDurableExecutionException);
        }

        final ErrorObject errorObject;
        var callbackWaitContext = getSubType() == OperationSubType.CALLBACK ? findWaitForCallbackContext() : null;
        if (callbackWaitContext != null) {
            // The callback container exposes the same failure as its inner wait-for-callback context. Store the inner
            // error so replay sees the same error object as the native wait-for-callback operation.
            var contextDetails = callbackWaitContext.contextDetails();
            errorObject = contextDetails != null ? contextDetails.error() : null;
        } else if (exception instanceof DurableOperationException opEx) {
            errorObject = opEx.getErrorObject();
        } else {
            errorObject = isCallbackContainer()
                    ? serializeException(exception, wrappedChildSerDesContext("exception"))
                    : serializeException(exception);
        }

        var op = createVirtualOperation(errorObject);
        cachedOperationResult.set(DeserializedOperationResult.failed(translateException(op, errorObject)));

        // Skip checkpointing if
        // - parent ConcurrencyOperation has already completed, preventing race conditions where a child finishes after
        // the parent has already succeeded.
        // - this child is not a direct child of a parent context (i.e. nestingType == FLAT), such as a parallel branch.
        if ((parentOperation != null && parentOperation.isOperationCompleted()) || isVirtual) {
            if (isVirtual) {
                fireOnOperationEnd(null, exception, false);
            }
            markAlreadyCompleted();
            return;
        }

        sendOperationUpdate(
                OperationUpdate.builder().action(OperationAction.FAIL).error(errorObject));
    }

    @Override
    public T get() {
        var op = waitForOperationCompletion();
        if (cachedOperationResult.get() != null) {
            // we have a result, just return it directly
            return cachedOperationResult.get().get();
        }

        if (op.status() == OperationStatus.SUCCEEDED) {
            var contextDetails = op.contextDetails();
            var result = (contextDetails != null) ? contextDetails.result() : null;
            return isCallbackContainer() ? deserializeResult(result, callerResultContext()) : deserializeResult(result);
        } else {
            var contextDetails = op.contextDetails();
            var errorObject = (contextDetails != null) ? contextDetails.error() : null;

            ExceptionHelper.sneakyThrow(translateException(op, errorObject));
            return null;
        }
    }

    /**
     * Returns the stored result payload of a child context without deserializing it, together with the context the
     * payload was serialized under.
     *
     * <p>The callback container uses this to checkpoint the inner wait-for-callback payload unchanged. The context must
     * stay with the payload because an outer caller-facing deserialization has to use the same identity.
     */
    private SerializedChildContextResult serializedChildContextResult() {
        var op = waitForOperationCompletion();
        var cached = cachedOperationResult.get();
        if (cached != null && cached.status() != OperationStatus.SUCCEEDED) {
            cached.get();
        }

        if (op.status() == OperationStatus.SUCCEEDED) {
            if (childResultCaptured) {
                return new SerializedChildContextResult(
                        serializedChildResult, deserializedChildResult, true, serDesContext("result"));
            }
            var contextDetails = op.contextDetails();
            var serialized = contextDetails != null ? contextDetails.result() : null;
            return new SerializedChildContextResult(serialized, null, false, serDesContext("result"));
        }

        var contextDetails = op.contextDetails();
        var errorObject = contextDetails != null ? contextDetails.error() : null;
        ExceptionHelper.sneakyThrow(translateException(op, errorObject));
        return null;
    }

    private SerDesContext callerResultContext() {
        return wrappedResultContext != null ? wrappedResultContext : wrappedChildSerDesContext("result");
    }

    /**
     * Returns the context identity of the inner wait-for-callback operation. The callback container's inner operation
     * is the first operation in its child context, so its ID is also derivable when replay pruned the child state.
     */
    private SerDesContext wrappedChildSerDesContext(String payloadRole) {
        var waitContext = findWaitForCallbackContext();
        var innerOperationId =
                waitContext != null ? waitContext.id() : new OperationIdGenerator(getOperationId()).nextOperationId();
        return new SerDesContext(
                getContext().getExecutionManager().getDurableExecutionArn(),
                "operation/" + innerOperationId + "/" + payloadRole);
    }

    private Throwable translateException(Operation op, ErrorObject errorObject) {
        // Attempt to reconstruct and throw the original exception. A callback container copied the inner
        // wait-for-callback error object, so it must use the inner operation's exception identity.
        Throwable original = isCallbackContainer()
                ? deserializeException(errorObject, wrappedChildSerDesContext("exception"))
                : deserializeException(errorObject);
        if (original != null) {
            return original;
        }

        // throw a general failed exception if a user exception is not reconstructed
        return switch (getSubType()) {
            case WAIT_FOR_CALLBACK -> handleWaitForCallbackFailure(op);
            case CALLBACK -> handleCallbackContainerFailure(op);
            case MAP_ITERATION -> new MapIterationFailedException(op);
            case PARALLEL_BRANCH -> new ParallelBranchFailedException(op);
            case RUN_IN_CHILD_CONTEXT, WITH_RETRY -> new ChildContextFailedException(op);

            // the following subtypes should not be able to reach here
            case PARALLEL, MAP, WAIT_FOR_CONDITION, STEP, WAIT, CHAINED_INVOKE ->
                new IllegalStateException("Unexpected sub-type: " + getSubType());
        };
    }

    private Operation createVirtualOperation(ErrorObject errorObject) {
        return Operation.builder()
                .id(getOperationId())
                .name(getName())
                .type(OperationType.CONTEXT)
                .status(OperationStatus.FAILED)
                .contextDetails(ContextDetails.builder().error(errorObject).build())
                .build();
    }

    private Throwable handleWaitForCallbackFailure(Operation failedContext) {
        return translateWaitForCallbackFailure(failedContext);
    }

    private Throwable handleCallbackContainerFailure(Operation failedContext) {
        var waitContext = findWaitForCallbackContext();
        if (waitContext == null) {
            return new ChildContextFailedException(failedContext);
        }
        return translateWaitForCallbackFailure(waitContext);
    }

    private Operation findWaitForCallbackContext() {
        return getChildOperations().stream()
                .filter(child -> child.type() == OperationType.CONTEXT)
                .filter(child -> OperationSubType.WAIT_FOR_CALLBACK.getValue().equals(child.subType()))
                .findFirst()
                .orElse(null);
    }

    private Throwable translateWaitForCallbackFailure(Operation failedContext) {
        var childrenOps = executionManager.getChildOperations(failedContext.id());
        var callbackOp = childrenOps.stream()
                .filter(o -> o.type() == OperationType.CALLBACK)
                .findFirst()
                .orElse(null);
        var submitterOp = childrenOps.stream()
                .filter(o -> o.type() == OperationType.STEP)
                .findFirst()
                .orElse(null);
        var knownFailure = knownWaitForCallbackFailure(callbackOp, submitterOp);
        if (knownFailure != null) return knownFailure;

        // Completed child contexts may replay without their nested operations.
        // Report the stored context failure without guessing its callback/submitter
        // category or fabricating the child operation that is no longer available.
        if (callbackOp == null
                || callbackOp.callbackDetails() == null
                || submitterOp == null
                || submitterOp.stepDetails() == null) {
            return new ChildContextFailedException(failedContext);
        }

        return new IllegalStateException("Unknown waitForCallback status");
    }

    private Throwable knownWaitForCallbackFailure(Operation callbackOp, Operation submitterOp) {
        if (callbackOp == null || callbackOp.callbackDetails() == null) return null;
        if (callbackOp.status() == OperationStatus.FAILED) return new CallbackFailedException(callbackOp);
        if (callbackOp.status() == OperationStatus.TIMED_OUT) return new CallbackTimeoutException(callbackOp);
        if (submitterOp == null
                || submitterOp.stepDetails() == null
                || !isTerminalStatus(submitterOp.status())
                || submitterOp.status() == OperationStatus.SUCCEEDED) return null;

        var stepError = submitterOp.stepDetails().error();
        var stepFailure = StepInterruptedException.isStepInterruptedException(stepError)
                ? new StepInterruptedException(submitterOp)
                : new StepFailedException(submitterOp);
        return new CallbackSubmitterException(callbackOp, stepFailure);
    }
}
