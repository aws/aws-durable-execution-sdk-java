// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.operation;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.lambda.durable.DurableFuture;
import software.amazon.lambda.durable.context.BaseContext;
import software.amazon.lambda.durable.context.DurableContextImpl;
import software.amazon.lambda.durable.exception.DurableOperationException;
import software.amazon.lambda.durable.exception.IllegalDurableOperationException;
import software.amazon.lambda.durable.exception.NonDeterministicExecutionException;
import software.amazon.lambda.durable.exception.UnrecoverableDurableExecutionException;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.SuspendExecutionException;
import software.amazon.lambda.durable.execution.ThreadContext;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.model.OperationSubType;
import software.amazon.lambda.durable.plugin.PluginInfoConverter;
import software.amazon.lambda.durable.plugin.PluginRunner;
import software.amazon.lambda.durable.plugin.UserFunctionOutcome;
import software.amazon.lambda.durable.util.ExceptionHelper;

/**
 * Base class for all durable operations (STEP, WAIT, etc.).
 *
 * <p>Key methods:
 *
 * <ul>
 *   <li>{@code execute()} starts the operation (returns immediately)
 *   <li>{@code get()} blocks until complete and returns the result
 * </ul>
 *
 * <p>The separation allows:
 *
 * <ul>
 *   <li>Starting multiple async operations quickly
 *   <li>Blocking on results later when needed
 *   <li>Proper thread coordination via future
 * </ul>
 */
public abstract class BaseDurableOperation {
    private static final Logger logger = LoggerFactory.getLogger(BaseDurableOperation.class);

    private final OperationIdentifier operationIdentifier;
    protected final ExecutionManager executionManager;
    protected final CompletableFuture<BaseDurableOperation> completionFuture;
    protected final BaseDurableOperation parentOperation;
    protected final boolean isVirtual;
    protected final AtomicBoolean replayCompletedOperation = new AtomicBoolean(false);
    private final DurableContextImpl durableContext;
    private final AtomicReference<CompletableFuture<Void>> runningUserHandler = new AtomicReference<>(null);
    private final Object handlerOwnerLock = new Object();
    private Thread handlerOwner;
    private CompletableFuture<Void> handlerOwnerCompletion;
    private CompletableFuture<Void> interruptedHandlerCompletion;

    protected BaseDurableOperation(
            OperationIdentifier operationIdentifier,
            DurableContextImpl durableContext,
            BaseDurableOperation parentOperation) {
        this(operationIdentifier, durableContext, parentOperation, false);
    }

    /**
     * Constructs a new durable operation.
     *
     * @param operationIdentifier the unique identifier for this operation
     * @param durableContext the parent context this operation belongs to
     * @param parentOperation the parent operation if this is a branch/iteration of a ConcurrencyOperation
     * @param isVirtual whether this is a virtual operation that should not be persisted
     */
    protected BaseDurableOperation(
            OperationIdentifier operationIdentifier,
            DurableContextImpl durableContext,
            BaseDurableOperation parentOperation,
            boolean isVirtual) {
        this.operationIdentifier = operationIdentifier;
        this.parentOperation = parentOperation;
        this.durableContext = durableContext;
        this.executionManager = durableContext.getExecutionManager();
        this.isVirtual = isVirtual;

        this.completionFuture = new CompletableFuture<>();

        // register this operation in ExecutionManager so that the operation can receive updates from ExecutionManager
        executionManager.registerOperation(this, parentOperation);
    }

    public CompletableFuture<BaseDurableOperation> getCompletionFuture() {
        return completionFuture;
    }

    /** Gets the operation sub-type (e.g. RUN_IN_CHILD_CONTEXT, WAIT_FOR_CALLBACK). */
    public OperationSubType getSubType() {
        return operationIdentifier.subType();
    }

    /** Gets the unique identifier for this operation. */
    public String getOperationId() {
        return operationIdentifier.operationId();
    }

    /** Gets the operation name (may be null). */
    public String getName() {
        return operationIdentifier.name();
    }

    /** Gets the parent context. */
    protected DurableContextImpl getContext() {
        return durableContext;
    }

    /** Gets the operation type. */
    public OperationType getType() {
        return operationIdentifier.operationType();
    }

    /**
     * Starts the operation by checking for an existing checkpoint. If a checkpoint exists, validates and replays it;
     * otherwise starts fresh execution.
     */
    public void execute() {
        executionManager.rethrowPluginFatalIfPresent();
        if (isVirtual) {
            // Virtual operations are not checkpointed, but we still fire plugin hooks
            // so the OTel plugin can emit spans for map/parallel iterations.
            fireOnOperationStart(null);
            start();
        } else {
            var existing = getOperation();

            if (existing != null) {
                validateReplay(existing);
                if (ExecutionManager.isTerminalStatus(existing.status())) {
                    replayCompletedOperation.set(true);
                } else {
                    // Non-terminal operations are being replayed. Fire onOperationStart so plugins
                    // can observe all in-progress operations during replay, including WAIT/INVOKE/CALLBACK
                    // that are still pending.
                    fireOnOperationStart(existing);
                }

                // Fire onOperationEnd for operations that completed during suspension (between invocations).
                // The OTel plugin handles the missing onOperationStart by creating a continuation span linked
                // to the deterministic span ID from the original invocation.
                if (replayCompletedOperation.get()
                        && executionManager.isOperationUpdatedSinceLastInvocation(getOperationId())) {
                    fireOnOperationEnd(existing, extractErrorFromOperation(existing), true);
                }

                replay(existing);
            } else {
                durableContext.setExecutionMode();
                // Fire onOperationStart plugin hook (first execution, no existing operation)
                fireOnOperationStart(null);
                start();
            }
        }
    }

    /** Starts the operation on first execution (no existing checkpoint). */
    protected abstract void start();

    /**
     * Replays the operation from an existing checkpoint.
     *
     * @param existing the checkpointed operation state
     */
    protected abstract void replay(Operation existing);

    /**
     * Gets the Operation from ExecutionManager and update the replay state from REPLAY to EXECUTE if operation is not
     * found. Operation IDs are globally unique (prefixed for child contexts), so no parentId is needed for lookups.
     *
     * @return the operation if found, otherwise null
     */
    protected Operation getOperation() {
        return executionManager.getOperationAndUpdateReplayState(getOperationId());
    }

    /**
     * Gets the direct child Operations of this context operation
     *
     * @return list of the child Operations
     */
    protected List<Operation> getChildOperations() {
        return executionManager.getChildOperations(getOperationId());
    }

    /** Returns true if this operation has completed (successfully or exceptionally). */
    protected boolean isOperationCompleted() {
        return completionFuture.isDone();
    }

    /**
     * Waits for the first of the given operations to complete.
     *
     * @param operations operations to wait on
     * @return the first operation future to complete
     */
    public static DurableFuture<?> waitForFirstOperationCompletion(List<? extends BaseDurableOperation> operations) {
        if (operations == null || operations.isEmpty()) {
            throw new IllegalArgumentException("waitForFirstOperationCompletion requires at least one operation");
        }

        var executionManager = getExecutionManager(operations);

        return executionManager.waitForFirstOperationCompletion(operations);
    }

    private static ExecutionManager getExecutionManager(List<? extends BaseDurableOperation> operations) {
        var first = operations.get(0);
        if (first == null) {
            throw new IllegalArgumentException("waitForFirstOperationCompletion requires non-null operations");
        }

        var executionManager = first.executionManager;
        for (var operation : operations) {
            if (operation == null) {
                throw new IllegalArgumentException("waitForFirstOperationCompletion requires non-null operations");
            }
            if (operation.executionManager != executionManager) {
                throw new IllegalArgumentException(
                        "waitForFirstOperationCompletion requires operations from the same ExecutionManager");
            }
        }
        return executionManager;
    }

    /**
     * Waits for the operation to complete. Deregisters the current thread to allow Lambda suspension if the operation
     * is still in progress, then re-registers when the operation completes.
     *
     * @return the completed operation
     */
    protected Operation waitForOperationCompletion() {
        executionManager.waitForOperationCompletion(this);

        if (isVirtual) {
            // We don't  store virtual operations so they don't corresponding Operation in storage
            return null;
        } else {
            // Get result based on status
            var op = getOperation();
            if (op == null) {
                throw terminateExecutionWithIllegalDurableOperationException(
                        String.format("%s operation not found: %s", getType(), getOperationId()));
            }
            // An operation that was not finished when the invocation started (a retried step, or a wait, callback or
            // invoke still in progress) completed during this invocation, so its result is new. An operation that was
            // already finished is new only if it completed while the execution was suspended.
            var resultIsNew = !executionManager.wasCompletedAtInvocationStart(getOperationId())
                    || executionManager.isOperationUpdatedSinceLastInvocation(getOperationId());
            // Child contexts have their own rule, see ChildContextOperation#get.
            if (resultIsNew && !(this instanceof ChildContextOperation)) {
                moveConsumerToExecutionMode();
            }
            return op;
        }
    }

    /**
     * Takes the context that reads a new result out of replay. That context can differ from the operation's owner when
     * a future crosses contexts. Call it only on the thread of the user code that reads the result.
     */
    protected void moveConsumerToExecutionMode() {
        if (BaseContext.getCurrentContext() instanceof DurableContextImpl consumer) {
            consumer.setExecutionMode();
        }
    }

    /**
     * Runs an operation's handler on a user-executor thread, managing thread registration and suspension.
     *
     * <p>This method is responsible only for thread/executor/suspension scaffolding. Plugin user-function hooks are
     * fired by {@link #runUserFunction(Integer, java.util.function.Supplier)}, which operations wrap around the actual
     * user function so a user failure is reported through the hook boundary.
     *
     * @param runnable the operation handler to run (typically wraps a {@link #runUserFunction} call)
     * @param threadType the thread type (STEP or CONTEXT)
     */
    protected void runUserHandler(Runnable runnable, ThreadType threadType) {
        executionManager.rethrowPluginFatalIfPresent();
        String operationId = getOperationId();
        logger.debug("Starting user handler for operation {} ({})", operationId, threadType);
        Runnable wrapped = () -> {
            executionManager.setCurrentThreadContext(new ThreadContext(operationId, threadType));

            try {
                // A task accepted before another hook failed may only now be starting on its worker.
                executionManager.rethrowPluginFatalIfPresent();
                if (executionManager.isCheckpointTokenRevoked()) {
                    throw new SuspendExecutionException();
                }
                runnable.run();
            } catch (Throwable throwable) {
                executionManager.rethrowPluginFatalIfPresent();
                // Operations wrap the user function and handle all outcomes except for SuspendExecutionException.
                // Anything else reaching here is unexpected and terminates the execution.
                if (!executionManager.isExecutionCompletedExceptionally()
                        && !(throwable instanceof SuspendExecutionException)) {
                    // A failed checkpoint sent from an operation's own failure handling, such as a step RETRY or
                    // FAIL, keeps its classification, so a retryable one ends the invocation as RETRYING.
                    if (ExceptionHelper.unwrapCompletableFuture(throwable)
                            instanceof UnrecoverableDurableExecutionException unrecoverable) {
                        throw terminateExecution(unrecoverable);
                    }
                    logger.error("An unhandled exception is thrown from user function: ", throwable);
                    throw terminateExecutionWithIllegalDurableOperationException(
                            "An unhandled exception is thrown from user function: " + throwable);
                }
            } finally {
                if (operationId != null) {
                    try {
                        logger.trace("deregistering thread {} after running user handler {}", operationId, getName());
                        // if this is a child context or a step context, we need to
                        // deregister the context's thread from the execution manager
                        deregisterActiveThread(operationId);
                    } catch (SuspendExecutionException e) {
                        // Expected when this is the last active thread. Must catch here because:
                        // 1/ This runs in a worker thread detached from handlerFuture
                        // 2/ Uncaught exception would prevent stepAsync().get() from resume
                        // Suspension/Termination is already signaled via
                        // suspendExecutionFuture/terminateExecutionFuture
                        // before the throw.
                    }
                }
            }
        };

        // runUserHandler is used to ensure that only one user handler is running at a time
        if (runningUserHandler.get() != null && !runningUserHandler.get().isDone()) {
            logger.error("User handler already running for operation {} ({})", getOperationId(), threadType);
            throw terminateExecutionWithIllegalDurableOperationException(
                    "User handler already running: " + getOperationId());
        }

        // Thread registration is intentionally split across two threads:
        // 1. registerActiveThread on the PARENT thread — ensures the child is tracked before the
        //    parent can deregister and trigger suspension (race prevention).
        // 2. setCurrentContext on the CHILD thread — sets the ThreadLocal so operations inside
        //    the child context know which context they belong to.
        // registerActiveThread is idempotent (no-op if already registered).
        registerActiveThread(operationId);

        var completion = new CompletableFuture<Void>();
        runningUserHandler.set(completion);
        Runnable observed = (Runnable & CompletableFuture.AsynchronousCompletionTask) () -> {
            synchronized (handlerOwnerLock) {
                handlerOwner = Thread.currentThread();
                handlerOwnerCompletion = completion;
            }
            try {
                wrapped.run();
                executionManager.rethrowPluginFatalIfPresent();
                clearHandlerOwner(completion);
                completion.complete(null);
            } catch (Throwable failure) {
                clearHandlerOwner(completion);
                completion.completeExceptionally(failure);
                // Settle accepted work before propagating on either an async worker or the direct caller. The
                // invocation boundary still finalizes plugins, but the operation call must not return normally.
                executionManager.rethrowPluginFatalIfPresent();
            } finally {
                clearHandlerOwner(completion);
            }
        };
        try {
            executionManager.executeOperationTask(this, observed, failure -> {
                // A task cancelled before entry has no worker finally block to release its active registration.
                if (operationId != null) executionManager.cancelThreadRegistration(operationId);
                if (failure != null) completion.completeExceptionally(failure);
                else completion.complete(null);
            });
        } catch (Throwable failure) {
            // No accepted task will settle a rejected submission. Complete the published future so shutdown cannot
            // wait forever, and remove its reservation without turning submission failure into suspension.
            if (completion.completeExceptionally(failure) && operationId != null) {
                executionManager.cancelThreadRegistration(operationId);
            }
            ExceptionHelper.sneakyThrow(failure);
        }
    }

    private void clearHandlerOwner(CompletableFuture<Void> completion) {
        synchronized (handlerOwnerLock) {
            // Revoke interruption before publishing completion and invoking callbacks. A callback may start a new
            // attempt, so an older runnable's finally must not clear that new owner.
            if (handlerOwnerCompletion == completion) {
                handlerOwner = null;
                handlerOwnerCompletion = null;
            }
        }
    }

    /**
     * Runs a user-provided function inside the plugin user-function hook boundary.
     *
     * <p>Fires {@code onUserFunctionStart} before invoking the function and {@code onUserFunctionEnd} after. The
     * function's exception propagates through this boundary so the end hook reports the true outcome, mirroring the
     * JS/Python SDKs. Retry and checkpoint handling stays in the caller's surrounding try/catch, outside this boundary.
     *
     * <p>{@code onUserFunctionEnd} fires for failures and suspensions alike so plugins (e.g. OTel) can end/clean up the
     * attempt rather than leak state; the original throwable is always re-thrown to the caller.
     *
     * @param attempt the 1-based attempt number for steps/waitForCondition, or null for context operations
     * @param userFunction the user function to invoke
     * @param <T> the user function's result type
     * @return the user function's result
     */
    protected <T> T runUserFunction(Integer attempt, Supplier<T> userFunction) {
        var pluginRunner = getPluginRunner().captureUserFunctionHooks();
        var startInfo = PluginInfoConverter.toUserFunctionStartInfo(
                operationIdentifier,
                durableContext.getParentId(),
                executionManager.wasObservedAtInvocationStart(getOperationId()),
                attempt);
        pluginRunner.onUserFunctionStart(startInfo);
        T result;
        try {
            executionManager.rethrowPluginFatalIfPresent();
            result = userFunction.get();
            executionManager.rethrowPluginFatalIfPresent();
        } catch (Throwable e) {
            try {
                executionManager.rethrowPluginFatalIfPresent();
            } catch (Error fatal) {
                pluginRunner.onUserFunctionEndAfterFatal(
                        PluginInfoConverter.toUserFunctionEndInfo(startInfo, UserFunctionOutcome.FAILED, fatal), fatal);
                throw fatal;
            }
            var error = ExceptionHelper.unwrapCompletableFuture(e);
            if (error == null) {
                error = e;
            }
            var outcome = error instanceof SuspendExecutionException
                    ? UserFunctionOutcome.INCOMPLETE
                    : UserFunctionOutcome.FAILED;
            pluginRunner.onUserFunctionEnd(PluginInfoConverter.toUserFunctionEndInfo(startInfo, outcome, error));
            ExceptionHelper.sneakyThrow(e);
            return null; // unreachable — sneakyThrow always throws
        }
        pluginRunner.onUserFunctionEnd(
                PluginInfoConverter.toUserFunctionEndInfo(startInfo, UserFunctionOutcome.SUCCEEDED, null));
        return result;
    }

    /**
     * Receives operation updates from ExecutionManager. Completes the internal future when the operation reaches a
     * terminal status, unblocking any threads waiting on this operation.
     *
     * @param operation the updated operation state
     */
    public void onCheckpointComplete(Operation operation) {
        if (ExecutionManager.isTerminalStatus(operation.status())) {
            // This method handles only terminal status updates. Override this method if a DurableOperation needs to
            // handle other updates.
            logger.trace("In onCheckpointComplete, completing operation {} ({})", getOperationId(), completionFuture);

            // Fire onOperationEnd plugin hook — operation reached terminal status for the first time (not replay)
            if (!replayCompletedOperation.get()) {
                fireOnOperationEnd(operation, extractErrorFromOperation(operation), false);
            }

            markCompletionFutureCompleted();
        }
    }

    /**
     * Publishes a checkpoint update and notifies this operation under the same lock used by operation waiters.
     *
     * @param operation the updated operation state
     * @param publishUpdate publishes the operation to execution state
     */
    public final void processCheckpointUpdate(Operation operation, Runnable publishUpdate) {
        executionManager.processCheckpointUpdate(this, operation, publishUpdate);
    }

    /** Marks the operation as already completed (in replay). */
    protected void markAlreadyCompleted() {
        // When the operation is already completed in a replay, we complete completionFuture immediately
        // so that the `get` method will be unblocked and the context thread will be registered
        logger.trace("In markAlreadyCompleted, completing operation: {} ({}).", getOperationId(), completionFuture);
        markCompletionFutureCompleted();
    }

    private void markCompletionFutureCompleted() {
        // Completing the future here will also run any other completion stages that have been attached to the future.
        // In our case, other contexts may have attached a function to reactivate themselves, so they will definitely
        // have a chance to reactivate before we finish completing and deactivating whatever operations were
        // checkpointed.
        executionManager.completeOperation(this);
    }

    /**
     * Terminates the execution with the given exception.
     *
     * @param exception the unrecoverable exception
     * @return never returns normally; always throws
     */
    protected RuntimeException terminateExecution(UnrecoverableDurableExecutionException exception) {
        executionManager.terminateExecution(exception);
        // Exception is already thrown from above. Keep the throw statement below to make tests happy
        throw exception;
    }

    /**
     * Terminates the execution with an {@link IllegalDurableOperationException}.
     *
     * @param message the error message
     * @return never returns normally; always throws
     */
    protected RuntimeException terminateExecutionWithIllegalDurableOperationException(String message) {
        return terminateExecution(new IllegalDurableOperationException(message));
    }

    /**
     * Registers a thread as active in the execution manager.
     *
     * @param threadId the thread identifier to register
     */
    protected void registerActiveThread(String threadId) {
        logger.trace(
                "registering thread {} when operation {} ({}) completed ({})",
                threadId,
                getOperation(),
                getType(),
                completionFuture);
        executionManager.registerActiveThread(threadId);
    }

    protected void deregisterActiveThread(String threadId) {
        // Operation not done yet
        logger.trace(
                "deregistering thread {} when waiting for operation {} ({}) to complete ({})",
                getCurrentThreadContext().threadId(),
                getOperation(),
                getType(),
                completionFuture);

        executionManager.deregisterActiveThread(threadId);
    }

    /** Returns the current thread's context from the execution manager. */
    protected ThreadContext getCurrentThreadContext() {
        return executionManager.getCurrentThreadContext();
    }

    /** Polls the backend for updates to this operation. */
    protected CompletableFuture<Operation> pollForOperationUpdates() {
        return executionManager.pollForOperationUpdates(getOperationId());
    }

    /**
     * Polls the backend for updates to this operation at a specific time.
     *
     * @param at the time to poll for updates
     * @return a future that completes with the updated operation
     */
    protected CompletableFuture<Operation> pollForOperationUpdates(Instant at) {
        return executionManager.pollForOperationUpdates(getOperationId(), at);
    }

    /** Sends an operation update synchronously (blocks until the update is acknowledged). */
    protected void sendOperationUpdate(OperationUpdate.Builder builder) {
        sendOperationUpdateAsync(builder).join();
    }

    /** Sends an operation update asynchronously. */
    protected CompletableFuture<Void> sendOperationUpdateAsync(OperationUpdate.Builder builder) {
        var update = buildOperationUpdate(builder);
        if (replayCompletedOperation.get()) {
            // We are replaying a completed operation, so complete the completableFuture without checkpointing
            logger.debug("Skipping send operation update for replay completed operation: {}", getOperationId());
            onCheckpointComplete(getOperation());
            return CompletableFuture.completedFuture(null);
        } else {
            return executionManager.sendOperationUpdate(update);
        }
    }

    /**
     * Sends an operation update that no caller waits for.
     *
     * @see ExecutionManager#sendOperationUpdateInBackground(OperationUpdate)
     */
    protected void sendOperationUpdateInBackground(OperationUpdate.Builder builder) {
        executionManager.sendOperationUpdateInBackground(buildOperationUpdate(builder));
    }

    private OperationUpdate buildOperationUpdate(OperationUpdate.Builder builder) {
        return builder.id(getOperationId())
                .name(getName())
                .type(getType())
                .subType(getSubType().getValue())
                .parentId(durableContext.getParentId())
                .build();
    }

    /** Validates that current operation matches checkpointed operation during replay. */
    protected void validateReplay(Operation checkpointed) {
        if (checkpointed == null || checkpointed.type() == null) {
            return; // First execution, no validation needed
        }

        if (!checkpointed.type().equals(getType())) {
            throw terminateExecution(new NonDeterministicExecutionException(String.format(
                    "Operation type mismatch for \"%s\". Expected %s, got %s",
                    getOperationId(), checkpointed.type(), getType())));
        }

        if (!Objects.equals(checkpointed.name(), getName())) {
            throw terminateExecution(new NonDeterministicExecutionException(String.format(
                    "Operation name mismatch for \"%s\". Expected \"%s\", got \"%s\"",
                    getOperationId(), checkpointed.name(), getName())));
        }

        if (!Objects.equals(checkpointed.subType(), getSubType().getValue())) {
            throw terminateExecution(new NonDeterministicExecutionException(String.format(
                    "Operation subType mismatch for \"%s\". Expected \"%s\", got \"%s\"",
                    getOperationId(), checkpointed.subType(), getSubType())));
        }
    }

    /**
     * Requests cooperative owner interruption after an invocation has failed fatally. The actual completion future is
     * left pending until the owner unwinds. Synchronization prevents interrupting a worker after it has been reused.
     */
    public void interruptRunningUserHandler() {
        synchronized (handlerOwnerLock) {
            if (handlerOwner != null
                    && handlerOwner != Thread.currentThread()
                    && !handlerOwnerCompletion.isDone()
                    && interruptedHandlerCompletion != handlerOwnerCompletion) {
                interruptedHandlerCompletion = handlerOwnerCompletion;
                handlerOwner.interrupt();
            }
        }
    }

    /** Whether this caller is the current operation attempt's owner, which must never await itself. */
    public boolean isRunningUserHandlerOwner() {
        synchronized (handlerOwnerLock) {
            return handlerOwner == Thread.currentThread();
        }
    }

    public CompletableFuture<Void> getRunningUserHandler() {
        return runningUserHandler.get();
    }

    // ─── Plugin hook helpers ─────────────────────────────────────────────

    /**
     * Returns this invocation's plugin runner, scoped to the ExecutionManager of this invocation. Falls back to a no-op
     * runner when the manager does not provide one (mocked managers in unit tests).
     */
    private PluginRunner getPluginRunner() {
        var pluginRunner = executionManager.getPluginRunner();
        return pluginRunner != null ? pluginRunner : PluginRunner.noOp();
    }

    /** Fires onOperationStart plugin hook. */
    private void fireOnOperationStart(Operation existing) {
        var info = PluginInfoConverter.toOperationInfo(existing, operationIdentifier, durableContext.getParentId());
        getPluginRunner().onOperationStart(info);
    }

    /** Fires onOperationEnd plugin hook when an operation reaches terminal status. */
    protected void fireOnOperationEnd(Operation operation, Throwable error, boolean isReplay) {
        var info = PluginInfoConverter.toOperationEndInfo(
                operation, operationIdentifier, durableContext.getParentId(), isReplay, error);
        getPluginRunner().onOperationEnd(info);
    }

    /**
     * Extracts an error for plugin metadata from a failed, timed-out, or stopped operation. Other statuses and an
     * absent error container return null. A present container remains represented even when it has no members.
     */
    public static Throwable extractErrorFromOperation(Operation operation) {
        if (operation.status() != OperationStatus.FAILED
                && operation.status() != OperationStatus.TIMED_OUT
                && operation.status() != OperationStatus.STOPPED) {
            return null;
        }
        var errorObject = getErrorObject(operation);
        if (errorObject == null) {
            return null;
        }
        return new DurableOperationException(operation, errorObject);
    }

    /** Extracts the ErrorObject from an operation based on its type. */
    public static ErrorObject getErrorObject(Operation operation) {
        if (operation.type() == null) {
            return null;
        }
        return switch (operation.type()) {
            case STEP ->
                operation.stepDetails() != null ? operation.stepDetails().error() : null;
            case CHAINED_INVOKE ->
                operation.chainedInvokeDetails() != null
                        ? operation.chainedInvokeDetails().error()
                        : null;
            case CALLBACK ->
                operation.callbackDetails() != null
                        ? operation.callbackDetails().error()
                        : null;
            case CONTEXT ->
                operation.contextDetails() != null ? operation.contextDetails().error() : null;
            default -> null;
        };
    }
}
