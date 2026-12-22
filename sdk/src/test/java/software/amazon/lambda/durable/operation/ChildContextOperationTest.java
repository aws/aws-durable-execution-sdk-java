// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.operation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.lambda.model.ContextDetails;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationAction;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.TestUtils;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.ParallelConfig;
import software.amazon.lambda.durable.config.RunInChildContextConfig;
import software.amazon.lambda.durable.context.BaseContext;
import software.amazon.lambda.durable.context.DurableContextImpl;
import software.amazon.lambda.durable.exception.ChildContextFailedException;
import software.amazon.lambda.durable.exception.NonDeterministicExecutionException;
import software.amazon.lambda.durable.exception.SerDesException;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.ThreadContext;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.model.OperationSubType;
import software.amazon.lambda.durable.serde.JacksonSerDes;
import software.amazon.lambda.durable.serde.SerDes;

/** Unit tests for ChildContextOperation. */
class ChildContextOperationTest {

    private static final class SerializationOnlySerDes implements SerDes {
        @Override
        public String serialize(Object value) {
            return "\"serialized\"";
        }

        @Override
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            throw new SerDesException("cannot deserialize");
        }
    }

    private static final class NormalizingSerDes implements SerDes {
        @Override
        public String serialize(Object value) {
            return "\"serialized\"";
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            return (T) "deserialized";
        }
    }

    private static final JacksonSerDes SERDES = new JacksonSerDes();

    private DurableContextImpl durableContext;
    private ExecutionManager executionManager;

    @BeforeEach
    void setUp() {
        durableContext = mock(DurableContextImpl.class);
        executionManager = mock(ExecutionManager.class);
        when(durableContext.getExecutionManager()).thenReturn(executionManager);
        when(executionManager.getCurrentThreadContext()).thenReturn(new ThreadContext("Root", ThreadType.CONTEXT));
        when(durableContext.getDurableConfig()).thenReturn(createConfig());
        TestUtils.executeOperationTasks(executionManager, durableContext);
        MockExecutionManagerSupport.stubWaitForOperationCompletion(executionManager);
    }

    private DurableConfig createConfig() {
        return createConfig(true);
    }

    private DurableConfig createConfig(boolean deserializeAfterSerialization) {
        return DurableConfig.builder()
                .withExecutorService(Executors.newCachedThreadPool())
                .withDeserializeAfterSerialization(deserializeAfterSerialization)
                .build();
    }

    private static final OperationIdentifier OPERATION_IDENTIFIER =
            OperationIdentifier.of("1", "test-context", OperationSubType.RUN_IN_CHILD_CONTEXT);

    private ChildContextOperation<String> createOperation(Function<DurableContext, String> func) {
        return createOperation(func, SERDES);
    }

    private ChildContextOperation<String> createOperation(Function<DurableContext, String> func, SerDes serDes) {
        return new ChildContextOperation<>(
                OPERATION_IDENTIFIER,
                func,
                TypeToken.get(String.class),
                RunInChildContextConfig.builder().serDes(serDes).build(),
                durableContext);
    }

    private ChildContextOperation<String> createVirtualOperation(Function<DurableContext, String> func) {
        return createVirtualOperation(func, SERDES);
    }

    private ChildContextOperation<String> createVirtualOperation(Function<DurableContext, String> func, SerDes serDes) {
        return new ChildContextOperation<>(
                OPERATION_IDENTIFIER,
                func,
                TypeToken.get(String.class),
                RunInChildContextConfig.builder().serDes(serDes).isVirtual(true).build(),
                durableContext);
    }

    private ChildContextOperation<String> createOperationWithParent(
            Function<DurableContext, String> func, ConcurrencyOperation<?> parent) {
        return new ChildContextOperation<>(
                OPERATION_IDENTIFIER,
                func,
                TypeToken.get(String.class),
                RunInChildContextConfig.builder().serDes(SERDES).build(),
                durableContext,
                parent);
    }

    private ParallelOperation createCompletedParentOperation() {
        // Child completion synchronizes on the parent's future, which a constructor-free mock leaves null.
        var parent = new ParallelOperation(
                OperationIdentifier.of("parent", "parent-parallel", OperationSubType.PARALLEL),
                SERDES,
                durableContext,
                ParallelConfig.builder().build());
        parent.markAlreadyCompleted();
        return parent;
    }

    // ===== SUCCEEDED replay =====

    /** SUCCEEDED replay returns cached result without re-executing the function. */
    @Test
    void replaySucceededReturnsCachedResult() {
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("test-context")
                        .type(OperationType.CONTEXT)
                        .subType(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue())
                        .status(OperationStatus.SUCCEEDED)
                        .contextDetails(ContextDetails.builder()
                                .result("\"cached-value\"")
                                .build())
                        .build());

        var functionCalled = new AtomicBoolean(false);
        var operation = createOperation(ctx -> {
            functionCalled.set(true);
            return "should-not-execute";
        });

        operation.execute();
        var result = operation.get();

        assertEquals("cached-value", result);
        assertFalse(functionCalled.get(), "Function should not be called during SUCCEEDED replay");
    }

    /** Virtual contexts are always executed, even during SUCCEEDED replay. */
    @Test
    void executeVirtualContext() {
        var functionCalled = new AtomicBoolean(false);
        var operation = createVirtualOperation(ctx -> {
            functionCalled.set(true);
            return "should-execute";
        });

        operation.execute();
        var result = operation.get();

        assertEquals("should-execute", result);
        assertTrue(functionCalled.get(), "Function should be called during SUCCEEDED replay");
    }

    @Test
    void virtualChildReturnsDeserializedResult() {
        var operation = createVirtualOperation(ctx -> "raw", new NormalizingSerDes());

        operation.execute();

        assertEquals("deserialized", operation.get());
    }

    // ===== FAILED replay =====

    /** FAILED replay throws the original exception without re-executing. */
    @Test
    void replayFailedThrowsOriginalException() {
        var originalException = new IllegalArgumentException("bad input");
        var stackTrace = List.of("com.example.Test|method|Test.java|42");

        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("test-context")
                        .type(OperationType.CONTEXT)
                        .subType(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue())
                        .status(OperationStatus.FAILED)
                        .contextDetails(ContextDetails.builder()
                                .error(ErrorObject.builder()
                                        .errorType("java.lang.IllegalArgumentException")
                                        .errorMessage("bad input")
                                        .errorData(SERDES.serialize(originalException))
                                        .stackTrace(stackTrace)
                                        .build())
                                .build())
                        .build());

        var functionCalled = new AtomicBoolean(false);
        var operation = createOperation(ctx -> {
            functionCalled.set(true);
            return "should-not-execute";
        });

        operation.execute();

        var thrown = assertThrows(IllegalArgumentException.class, operation::get);
        assertEquals("bad input", thrown.getMessage());
        assertFalse(functionCalled.get(), "Function should not be called during FAILED replay");
    }

    /** FAILED replay falls back to ChildContextFailedException when original cannot be reconstructed. */
    @Test
    void replayFailedFallsBackToChildContextFailedException() {
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("test-context")
                        .type(OperationType.CONTEXT)
                        .subType(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue())
                        .status(OperationStatus.FAILED)
                        .contextDetails(ContextDetails.builder()
                                .error(ErrorObject.builder()
                                        .errorType("com.nonexistent.SomeException")
                                        .errorMessage("unknown error")
                                        .stackTrace(List.of("com.example.Test|method|Test.java|1"))
                                        .build())
                                .build())
                        .build());

        var operation = createOperation(ctx -> "unused");
        operation.execute();

        var thrown = assertThrows(ChildContextFailedException.class, operation::get);
        assertTrue(thrown.getMessage().contains("com.nonexistent.SomeException"));
        assertTrue(thrown.getMessage().contains("unknown error"));
    }

    // ===== Replay STARTED =====

    /** STARTED replay re-executes the child context (interrupted mid-execution). */
    @Test
    void replayStartedReExecutesChildContext() throws Exception {
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("test-context")
                        .type(OperationType.CONTEXT)
                        .subType(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue())
                        .status(OperationStatus.STARTED)
                        .build());
        // hasOperationsForContext for the child context ID "1"
        when(executionManager.hasOperationsForContext("1")).thenReturn(false);

        var functionCalled = new AtomicBoolean(false);
        var operation = createOperation(ctx -> {
            functionCalled.set(true);
            return "re-executed";
        });

        operation.execute();

        // Give the executor thread time to run
        Thread.sleep(100);
        assertTrue(functionCalled.get(), "Function should be re-executed for STARTED replay");
    }

    /**
     * A resumed child that completes in this invocation has a new result. A branch that a finished parallel left behind
     * runs again on every replay and is never recorded as completed, so its result is not new.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void consumingResumedChildResultLeavesReplayOnlyIfItsCompletionIsRecorded(boolean leftBehindByParallel)
            throws Exception {
        var started = Operation.builder()
                .id("1")
                .name("test-context")
                .type(OperationType.CONTEXT)
                .subType(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue())
                .status(OperationStatus.STARTED)
                .build();
        var completed = started.toBuilder()
                .status(OperationStatus.SUCCEEDED)
                .contextDetails(ContextDetails.builder().result("\"done\"").build())
                .build();
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(started, leftBehindByParallel ? started : completed);
        var child = mock(DurableContextImpl.class);
        when(child.getDurableConfig()).thenReturn(createConfig());
        when(durableContext.createChildContext("1", "test-context", false)).thenReturn(child);
        var parallel = mock(ConcurrencyOperation.class);
        when(parallel.isOperationCompleted()).thenReturn(true);
        var operation = new ChildContextOperation<>(
                OPERATION_IDENTIFIER,
                ctx -> "done",
                TypeToken.get(String.class),
                RunInChildContextConfig.builder().serDes(SERDES).build(),
                durableContext,
                leftBehindByParallel ? parallel : null);
        var consumer = mock(DurableContextImpl.class);

        DurableContextImpl.setCurrentContext(consumer);
        try {
            operation.execute();
            operation.getRunningUserHandler().get(5, TimeUnit.SECONDS);
            if (!leftBehindByParallel) {
                operation.onCheckpointComplete(completed);
            }
            verify(consumer, never()).setExecutionMode();

            assertEquals("done", operation.get());
            verify(durableContext, never()).setExecutionMode();
            verify(consumer, times(leftBehindByParallel ? 0 : 1)).setExecutionMode();
        } finally {
            BaseContext.CONTEXT.remove();
        }
    }

    // ===== ReplayChildren path =====

    /** SUCCEEDED with replayChildren=true re-executes to reconstruct the result. */
    @Test
    void replayChildrenReExecutesToReconstructResult() throws Exception {
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("test-context")
                        .type(OperationType.CONTEXT)
                        .subType(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue())
                        .status(OperationStatus.SUCCEEDED)
                        .contextDetails(
                                ContextDetails.builder().replayChildren(true).build())
                        .build());
        var child = mock(DurableContextImpl.class);
        when(child.getDurableConfig()).thenReturn(createConfig());
        when(durableContext.createChildContext("1", "test-context", false)).thenReturn(child);
        when(executionManager.wasCompletedAtInvocationStart("1")).thenReturn(true);
        var consumer = mock(DurableContextImpl.class);

        var functionCalled = new AtomicBoolean(false);
        var operation = createOperation(ctx -> {
            functionCalled.set(true);
            return "reconstructed-value";
        });

        DurableContextImpl.setCurrentContext(consumer);
        try {
            operation.execute();
            operation.getRunningUserHandler().get(5, TimeUnit.SECONDS);
            assertEquals("reconstructed-value", operation.get());
            assertTrue(functionCalled.get(), "Function should be re-executed for replayChildren path");
            verify(consumer, never()).setExecutionMode();
        } finally {
            BaseContext.CONTEXT.remove();
        }
    }

    // ===== Non-deterministic detection =====

    /** Type mismatch during replay terminates execution. */
    @Test
    void replayWithTypeMismatchTerminatesExecution() {
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("test-context")
                        .type(OperationType.STEP) // Wrong type — should be CONTEXT
                        .status(OperationStatus.SUCCEEDED)
                        .build());

        var operation = createOperation(ctx -> "unused");

        assertThrows(NonDeterministicExecutionException.class, operation::execute);
    }

    /** Name mismatch during replay terminates execution. */
    @Test
    void replayWithNameMismatchTerminatesExecution() {
        when(executionManager.getOperationAndUpdateReplayState("1"))
                .thenReturn(Operation.builder()
                        .id("1")
                        .name("different-name") // Wrong name
                        .type(OperationType.CONTEXT)
                        .status(OperationStatus.SUCCEEDED)
                        .contextDetails(
                                ContextDetails.builder().result("\"value\"").build())
                        .build());

        var operation = createOperation(ctx -> "unused");

        assertThrows(NonDeterministicExecutionException.class, operation::execute);
    }

    // ===== Parent ConcurrencyOperation support =====

    /** Child skips success checkpoint when parent operation has already completed. */
    @Test
    void childSkipsSuccessCheckpointWhenParentAlreadyCompleted() throws Exception {
        when(executionManager.getOperationAndUpdateReplayState("1")).thenReturn(null);

        var parent = createCompletedParentOperation();

        var operation = createOperationWithParent(ctx -> "result", parent);
        operation.execute();
        operation.getRunningUserHandler().get(5, TimeUnit.SECONDS);

        assertTrue(operation.isOperationCompleted(), "Child should complete even when its parent has completed");

        // sendOperationUpdate should only be called once for START, not for SUCCEED
        verify(executionManager, never())
                .sendOperationUpdate(argThat(update -> update.action() == OperationAction.SUCCEED));
    }

    /** Virtual child still validates result round-trip before skipping a success checkpoint. */
    @Test
    void virtualChildFailsWhenResultCannotBeDeserialized() throws Exception {
        when(executionManager.getOperationAndUpdateReplayState("1")).thenReturn(null);

        var operation = createVirtualOperation(ctx -> "result", new SerializationOnlySerDes());
        operation.execute();
        Thread.sleep(200);

        var thrown = assertThrows(ChildContextFailedException.class, operation::get);
        assertTrue(thrown.getMessage().contains(SerDesException.class.getName()));
        verify(executionManager, never())
                .sendOperationUpdate(argThat(update -> update.action() == OperationAction.SUCCEED));
        verify(executionManager, never())
                .sendOperationUpdate(argThat(update -> update.action() == OperationAction.FAIL));
    }

    /** Virtual child can skip result deserialization when disabled in DurableConfig. */
    @Test
    void virtualChildSucceedsWhenResultValidationDisabled() throws Exception {
        when(executionManager.getOperationAndUpdateReplayState("1")).thenReturn(null);
        when(durableContext.getDurableConfig()).thenReturn(createConfig(false));

        var operation = createVirtualOperation(ctx -> "result", new SerializationOnlySerDes());
        operation.execute();
        Thread.sleep(200);

        assertEquals("result", operation.get());
        verify(executionManager, never())
                .sendOperationUpdate(argThat(update -> update.action() == OperationAction.SUCCEED));
        verify(executionManager, never())
                .sendOperationUpdate(argThat(update -> update.action() == OperationAction.FAIL));
    }

    /** Child skips failure checkpoint when parent operation has already completed. */
    @Test
    void childSkipsFailureCheckpointWhenParentAlreadyCompleted() throws Exception {
        when(executionManager.getOperationAndUpdateReplayState("1")).thenReturn(null);

        var parent = createCompletedParentOperation();

        var operation = createOperationWithParent(
                ctx -> {
                    throw new RuntimeException("branch failed");
                },
                parent);
        operation.execute();
        operation.getRunningUserHandler().get(5, TimeUnit.SECONDS);

        assertTrue(operation.isOperationCompleted(), "Failed child should complete even when its parent has completed");

        // sendOperationUpdate should not be called with FAIL action
        verify(executionManager, never())
                .sendOperationUpdate(argThat(update -> update.action() == OperationAction.FAIL));
    }
}
