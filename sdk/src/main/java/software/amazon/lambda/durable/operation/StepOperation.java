// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.operation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationAction;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.awssdk.services.lambda.model.StepOptions;
import software.amazon.lambda.durable.StepContext;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.context.BaseContextImpl;
import software.amazon.lambda.durable.context.DurableContextImpl;
import software.amazon.lambda.durable.exception.DurableOperationException;
import software.amazon.lambda.durable.exception.StepFailedException;
import software.amazon.lambda.durable.exception.StepInterruptedException;
import software.amazon.lambda.durable.exception.UnrecoverableDurableExecutionException;
import software.amazon.lambda.durable.execution.SuspendExecutionException;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.logging.DurableLogger;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.retry.RetryStrategy;
import software.amazon.lambda.durable.util.ExceptionHelper;

/**
 * Durable operation that executes a user-provided function with retry support.
 *
 * <p>Steps are the primary unit of work in a durable execution. Each step is checkpointed before and after execution,
 * enabling automatic retry on failure and replay on re-invocation.
 *
 * @param <T> the result type of the step function
 */
public class StepOperation<T> extends SerializableDurableOperation<T> {
    private static final Integer FIRST_ATTEMPT = 1;

    private final Function<StepContext, T> function;
    private final StepConfig config;
    private final StepSemantics semantics;
    private final RetryStrategy retryStrategy;
    /**
     * The serialized result of an AT_LEAST_ONCE_ASYNC step. It is set before the SUCCEED checkpoint is sent, and the
     * service may not have answered that checkpoint yet. It is null for a null result, so
     * {@link #succeededWithoutWaiting} marks that it is set.
     */
    private volatile String unsavedResult;

    private volatile boolean succeededWithoutWaiting;

    public StepOperation(
            OperationIdentifier operationIdentifier,
            Function<StepContext, T> function,
            TypeToken<T> resultTypeToken,
            StepConfig config,
            DurableContextImpl durableContext) {
        super(operationIdentifier, resultTypeToken, config.serDes(), durableContext);

        this.function = function;
        this.config = config;
        this.semantics = config.semanticsPerRetryOrDefault(
                durableContext.getDurableConfig().getDefaultStepSemantics());
        this.retryStrategy =
                config.retryStrategyOrDefault(durableContext.getDurableConfig().getDefaultRetryStrategy());
    }

    /** Starts the operation. */
    @Override
    protected void start() {
        executeStepLogic(FIRST_ATTEMPT);
    }

    /** Replays the operation. */
    @Override
    protected void replay(Operation existing) {
        var attempt = existing.stepDetails() != null && existing.stepDetails().attempt() != null
                ? existing.stepDetails().attempt() + 1
                : FIRST_ATTEMPT;
        switch (existing.status()) {
            case SUCCEEDED, FAILED -> markAlreadyCompleted();
            case STARTED -> {
                if (isAtMostOnce()) {
                    // AT_MOST_ONCE: treat as interrupted, go through retry logic
                    handleStepFailure(new StepInterruptedException(existing), attempt, null, false);
                } else {
                    // AT_LEAST_ONCE: re-execute the step
                    executeStepLogic(attempt);
                }
            }
            // Step is pending retry - Start polling for PENDING -> READY transition
            case PENDING -> {
                if (existing.stepDetails() != null && existing.stepDetails().nextAttemptTimestamp() != null) {
                    pollReadyAndExecuteStepLogic(existing.stepDetails().nextAttemptTimestamp(), attempt, null);
                } else {
                    throw terminateExecutionWithIllegalDurableOperationException(
                            "Unexpected PENDING step without nextAttemptTimestamp: " + getOperationId());
                }
            }
            // Execute with current attempt
            case READY -> executeStepLogic(attempt);
            default ->
                throw terminateExecutionWithIllegalDurableOperationException(
                        "Unexpected step status: " + existing.status());
        }
    }

    private void pollReadyAndExecuteStepLogic(
            Instant nextAttemptInstant, int attempt, CompletableFuture<CompletableFuture<?>> previousWorker) {
        pollForOperationUpdates(nextAttemptInstant)
                .thenCompose(op -> op.status() == OperationStatus.READY
                        ? CompletableFuture.completedFuture(op)
                        : pollForOperationUpdates(nextAttemptInstant))
                .thenCompose(ignored -> executionManager.runCheckpointContinuation(this, () -> {
                    // Leave the serialized checkpoint callback before dispatching a configured executor. The lease
                    // spans retirement of the old attempt and registration of its replacement.
                    if (previousWorker != null) previousWorker.join().join();
                    if (!isOperationCompleted()) executeStepLogic(attempt);
                }));
    }

    private void executeStepLogic(int attempt) {
        var publishedWorker = new CompletableFuture<CompletableFuture<?>>();
        Runnable userHandler = () -> {
            if (isOperationCompleted()) return;
            // use a try-with-resources to
            // - add thread id/type to thread local when the step starts
            // - clear logger properties when the step finishes
            StepContext stepContext = getContext().createStepContext(getOperationId(), getName(), attempt);
            BaseContextImpl.setCurrentContext(stepContext);

            try (var ignored = DurableLogger.attachContext()) {
                try {
                    checkpointStarted();

                    // Execute the user function inside the plugin hook boundary so a failure is reported
                    // through onUserFunctionEnd; retry/checkpoint handling stays outside the boundary.
                    T result = runUserFunction(attempt, () -> function.apply(stepContext));

                    handleStepSucceeded(result);
                } catch (Throwable e) {
                    handleStepFailure(e, attempt, publishedWorker, true);
                }
            }
        };

        // Execute user provided step code in user-configured executor
        runUserHandler(userHandler, ThreadType.STEP);
        publishedWorker.complete(getRunningUserHandler());
    }

    private void checkpointStarted() {
        // Check if we need to send START
        var existing = getOperation();
        if (existing == null || existing.status() != OperationStatus.STARTED) {
            var startUpdate = OperationUpdate.builder().action(OperationAction.START);

            if (isAtMostOnce()) {
                // AT_MOST_ONCE: await START checkpoint before executing user code
                sendOperationUpdate(startUpdate);
            } else {
                // AT_LEAST_ONCE: fire-and-forget START checkpoint
                sendOperationUpdateAsync(startUpdate);
            }
        }
    }

    private void handleStepSucceeded(T result) {
        var serializedResult = serializeAndDeserializeResult(result);

        // Send SUCCEED
        var successUpdate =
                OperationUpdate.builder().action(OperationAction.SUCCEED).payload(serializedResult.serialized());

        if (semantics == StepSemantics.AT_LEAST_ONCE_ASYNC) {
            succeedWithoutWaiting(successUpdate, serializedResult.serialized());
            return;
        }

        // sendOperationUpdate must be synchronous here. When waiting for the return of this call,
        // the context threads waiting for the result of this step operation will be wakened up and registered.
        sendOperationUpdate(successUpdate);
    }

    /**
     * Completes the step before the service answers its SUCCEED checkpoint. The end hook fires later, in
     * onCheckpointComplete, when the service answers the SUCCEED, as for an AT_LEAST_ONCE step.
     */
    private void succeedWithoutWaiting(OperationUpdate.Builder successUpdate, String serializedResult) {
        // Set before sending, so get() returns this result even if the service answers before the step completes.
        unsavedResult = serializedResult;
        succeededWithoutWaiting = true;
        sendOperationUpdateInBackground(successUpdate);
        // Completing the step wakes and registers the context threads that wait for it, as sendOperationUpdate does.
        // If the service already answered, onCheckpointComplete completed the step and this call does nothing.
        executionManager.completeOperation(this);
    }

    private void handleStepFailure(
            Throwable exception,
            int attempt,
            CompletableFuture<CompletableFuture<?>> publishedWorker,
            boolean mayPause) {
        executionManager.rethrowPluginFatalIfPresent();
        exception = ExceptionHelper.unwrapCompletableFuture(exception);
        if (exception instanceof SuspendExecutionException suspendExecutionException) {
            throw suspendExecutionException;
        }
        if (exception instanceof UnrecoverableDurableExecutionException unrecoverableDurableExecutionException) {
            // terminate the execution and throw the exception if it's not recoverable
            throw terminateExecution(unrecoverableDurableExecutionException);
        }

        final ErrorObject errorObject;
        if (exception instanceof DurableOperationException durableOperationException) {
            errorObject = durableOperationException.getErrorObject();
        } else {
            errorObject = serializeException(exception);
        }

        var retryDecision = retryStrategy.makeRetryDecision(exception, attempt);

        if (retryDecision.shouldRetry()) {
            // Send RETRY
            var retryDelayInSeconds = Math.toIntExact(retryDecision.delay().toSeconds());
            var retryUpdate = OperationUpdate.builder()
                    .action(OperationAction.RETRY)
                    .error(errorObject)
                    .stepOptions(StepOptions.builder()
                            // RetryDecisions always produce integer number of seconds greater or equals to
                            // 1 (no sub-second numbers)
                            .nextAttemptDelaySeconds(retryDelayInSeconds)
                            .build());
            sendOperationUpdate(retryUpdate);

            if (mayPause && retryDecision.shouldPause() && pauseAfterRetry(attempt)) {
                // The RETRY checkpoint is saved and the service accepted the pause. End this invocation as PENDING.
                executionManager.suspendExecution();
                return;
            }

            // Poll for READY status and then execute the step again
            pollReadyAndExecuteStepLogic(Instant.now().plusSeconds(retryDelayInSeconds), attempt + 1, publishedWorker);
        } else {
            // Send FAIL - retries exhausted
            var failUpdate =
                    OperationUpdate.builder().action(OperationAction.FAIL).error(errorObject);
            sendOperationUpdate(failUpdate);
        }
    }

    /**
     * Asks Lambda to pause after the RETRY checkpoint was saved. Returns false when the client cannot pause or the
     * request fails, so the caller retries as usual.
     */
    private boolean pauseAfterRetry(int attempt) {
        var stepLabel = getName() != null ? getName() : getOperationId();
        var reason = String.format("Step \"%s\" failed attempt %d", stepLabel, attempt);
        try {
            getContext()
                    .getDurableConfig()
                    .getDurableExecutionClient()
                    .pauseExecution(
                            getContext().getExecutionArn(),
                            pauseClientToken(getContext().getExecutionArn(), getOperationId(), attempt),
                            reason);
            return true;
        } catch (RuntimeException e) {
            getContext()
                    .getLogger()
                    .warn(
                            "Could not pause the execution after step \"{}\" failed attempt {}. The step retries as usual.",
                            stepLabel,
                            attempt,
                            e);
            return false;
        }
    }

    /** Stable across a re-run of this attempt, and unique across executions, steps, and attempts. */
    static String pauseClientToken(String executionArn, String operationId, int attempt) {
        var value = "pause:" + executionArn + ":" + operationId + ":" + attempt;
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    @Override
    public T get() {
        executionManager.waitForOperationCompletion(this);
        if (succeededWithoutWaiting) {
            // The step succeeded in this invocation, so its result is new.
            moveConsumerToExecutionMode();
            // The SUCCEED checkpoint may not be answered yet, so storage may not hold the result.
            return deserializeResult(unsavedResult);
        }

        var op = waitForOperationCompletion();

        if (op.status() == OperationStatus.SUCCEEDED) {
            var stepDetails = op.stepDetails();
            var result = (stepDetails != null) ? stepDetails.result() : null;

            return deserializeResult(result);
        } else {
            var errorObject = op.stepDetails().error();

            // Throw StepInterruptedException directly for AT_MOST_ONCE interrupted steps
            if (StepInterruptedException.isStepInterruptedException(errorObject)) {
                throw new StepInterruptedException(op);
            }

            // Attempt to reconstruct and throw the original exception
            Throwable original = deserializeException(errorObject);
            if (original != null) {
                ExceptionHelper.sneakyThrow(original);
            }
            // Fallback: wrap in StepFailedException
            throw new StepFailedException(op);
        }
    }

    // The deprecated AT_MOST_ONCE_PER_RETRY is a separate constant with the same behavior. The deprecated
    // AT_LEAST_ONCE_PER_RETRY needs no check, because every semantics that is not checked here behaves as
    // at-least-once.
    @SuppressWarnings("deprecation")
    private boolean isAtMostOnce() {
        return semantics == StepSemantics.AT_MOST_ONCE || semantics == StepSemantics.AT_MOST_ONCE_PER_RETRY;
    }
}
