// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import software.amazon.awssdk.services.lambda.model.ChainedInvokeDetails;
import software.amazon.awssdk.services.lambda.model.CheckpointUpdatedExecutionState;
import software.amazon.awssdk.services.lambda.model.ContextDetails;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.awssdk.services.lambda.model.StepDetails;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.TestUtils;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.client.DurableExecutionClient;
import software.amazon.lambda.durable.config.CallbackConfig;
import software.amazon.lambda.durable.config.InvokeConfig;
import software.amazon.lambda.durable.config.MapConfig;
import software.amazon.lambda.durable.config.ParallelConfig;
import software.amazon.lambda.durable.config.RunInChildContextConfig;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.WaitForCallbackConfig;
import software.amazon.lambda.durable.config.WaitForConditionConfig;
import software.amazon.lambda.durable.exception.NonDeterministicExecutionException;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.OperationIdGenerator;
import software.amazon.lambda.durable.execution.SuspendExecutionException;
import software.amazon.lambda.durable.execution.ThreadContext;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.model.DurableExecutionInput;
import software.amazon.lambda.durable.model.OperationSubType;
import software.amazon.lambda.durable.model.WaitForConditionResult;

/** Tests the package-private explicit-ID path of {@link DurableContextImpl}. */
class DurableContextImplExplicitIdTest {
    private static final String EXECUTION_NAME = "349beff4-a89d-4bc8-a56f-af7a8af67a5f";
    private static final String EXECUTION_OP_ID = "20dae574-53da-37a1-bfd5-b0e2e6ec715d";
    private static final String EXECUTION_ARN = "arn:aws:lambda:us-east-1:123456789012:function:test/durable-execution/"
            + EXECUTION_NAME + "/" + EXECUTION_OP_ID;
    private static final Operation EXECUTION_OP = Operation.builder()
            .id(EXECUTION_OP_ID)
            .type(OperationType.EXECUTION)
            .status(OperationStatus.STARTED)
            .build();

    private static final String LOGICAL_ID = "dag-1-DAG_NODE_T_work";
    private static final String HASHED_ID = TestUtils.hashOperationId(LOGICAL_ID);

    private ExecutionManager manager;
    private DurableExecutionClient client;

    private DurableContextImpl createContext(Collection<Operation> initialOperations) {
        var operations = new ArrayList<Operation>(List.of(EXECUTION_OP));
        operations.addAll(initialOperations);
        var state =
                CheckpointUpdatedExecutionState.builder().operations(operations).build();
        client = TestUtils.createMockClient();
        manager = new ExecutionManager(
                new DurableExecutionInput(EXECUTION_ARN, "test-token", state),
                DurableConfig.builder().withDurableExecutionClient(client).build(),
                null);
        var context = DurableContextImpl.createRootContext(
                manager, DurableConfig.builder().build(), null);
        manager.registerActiveThread(null);
        manager.setCurrentThreadContext(new ThreadContext(null, ThreadType.CONTEXT));
        return context;
    }

    private Operation stored(String id) {
        return manager.getOperationsSnapshot().stream()
                .filter(op -> id.equals(op.id()))
                .findFirst()
                .orElse(null);
    }

    /** Returns the parent ID of the last checkpoint update sent for the operation ID. */
    @SuppressWarnings("unchecked")
    private String sentParentId(String id) {
        var captor = ArgumentCaptor.forClass(List.class);
        Mockito.verify(client, Mockito.atLeastOnce()).checkpoint(Mockito.any(), Mockito.any(), captor.capture());
        String parent = null;
        var found = false;
        for (var batch : captor.getAllValues()) {
            for (var update : (List<OperationUpdate>) batch) {
                if (id.equals(update.id())) {
                    parent = update.parentId();
                    found = true;
                }
            }
        }
        assertTrue(found, "no checkpoint update sent for " + id);
        return parent;
    }

    private static Operation completedStep(String id, String name, String result) {
        return Operation.builder()
                .id(id)
                .name(name)
                .type(OperationType.STEP)
                .subType(OperationSubType.STEP.getValue())
                .status(OperationStatus.SUCCEEDED)
                .stepDetails(StepDetails.builder().result(result).build())
                .build();
    }

    private static Operation completedContext(String id, String name, OperationSubType subType, String result) {
        return Operation.builder()
                .id(id)
                .name(name)
                .type(OperationType.CONTEXT)
                .subType(subType.getValue())
                .status(OperationStatus.SUCCEEDED)
                .contextDetails(ContextDetails.builder().result(result).build())
                .build();
    }

    // ---- acceptance 1: first run checkpoints under the hashed supplied ID ----

    @Test
    void stepRunsUnderHashedExplicitId() {
        var context = createContext(List.of());

        var result = context.stepAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        ctx -> "done",
                        StepConfig.builder().build())
                .get();

        assertEquals("done", result);
        var op = stored(HASHED_ID);
        assertNotNull(op);
        assertEquals("work", op.name());
        assertEquals(OperationSubType.STEP.getValue(), op.subType());
        assertNull(stored(LOGICAL_ID));
    }

    @Test
    void waitRunsUnderHashedExplicitId() {
        var context = createContext(List.of());

        var future = context.waitAsyncWithExplicitId(LOGICAL_ID, "work", Duration.ofMinutes(5));
        assertThrows(SuspendExecutionException.class, future::get);

        var op = stored(HASHED_ID);
        assertNotNull(op);
        assertEquals(OperationType.WAIT, op.type());
        assertEquals("work", op.name());
    }

    @Test
    void invokeRunsUnderHashedExplicitId() {
        var context = createContext(List.of());

        var future = context.invokeAsyncWithExplicitId(
                LOGICAL_ID,
                "work",
                "other-fn",
                "payload",
                TypeToken.get(String.class),
                InvokeConfig.builder().build());
        assertThrows(SuspendExecutionException.class, future::get);

        var op = stored(HASHED_ID);
        assertNotNull(op);
        assertEquals(OperationType.CHAINED_INVOKE, op.type());
        assertEquals("work", op.name());
    }

    @Test
    void waitForConditionRunsUnderHashedExplicitId() {
        var context = createContext(List.of());

        var result = context.waitForConditionAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        (state, ctx) -> WaitForConditionResult.stopPolling("ready"),
                        WaitForConditionConfig.<String>builder().build())
                .get();

        assertEquals("ready", result);
        var op = stored(HASHED_ID);
        assertNotNull(op);
        assertEquals(OperationSubType.WAIT_FOR_CONDITION.getValue(), op.subType());
        assertEquals("work", op.name());
    }

    @Test
    void childContextRunsUnderHashedExplicitId() {
        var context = createContext(List.of());

        var result = context.runInChildContextAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        child -> child.step("inner", String.class, s -> "x"),
                        RunInChildContextConfig.builder().build())
                .get();

        assertEquals("x", result);
        var op = stored(HASHED_ID);
        assertNotNull(op);
        assertEquals(OperationSubType.RUN_IN_CHILD_CONTEXT.getValue(), op.subType());
        // The inner operation counts from 1 inside the explicit-ID container.
        var inner = stored(TestUtils.hashOperationId(HASHED_ID + "-1"));
        assertNotNull(inner);
        assertEquals(HASHED_ID, sentParentId(inner.id()));
    }

    // ---- acceptance 2: replay from checkpoint without running the body ----

    @Test
    void stepReplaysFromCheckpointWithoutRunningBody() {
        var context = createContext(List.of(completedStep(HASHED_ID, "work", "\"cached\"")));
        var runs = new AtomicInteger();

        var result = context.stepAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        ctx -> {
                            runs.incrementAndGet();
                            return "new";
                        },
                        StepConfig.builder().build())
                .get();

        assertEquals("cached", result);
        assertEquals(0, runs.get());
    }

    @Test
    void waitReplaysFromCheckpoint() {
        var op = Operation.builder()
                .id(HASHED_ID)
                .name("work")
                .type(OperationType.WAIT)
                .subType(OperationSubType.WAIT.getValue())
                .status(OperationStatus.SUCCEEDED)
                .build();
        var context = createContext(List.of(op));

        assertEquals(
                null,
                context.waitAsyncWithExplicitId(LOGICAL_ID, "work", Duration.ofMinutes(5))
                        .get());
    }

    @Test
    void invokeReplaysFromCheckpoint() {
        var op = Operation.builder()
                .id(HASHED_ID)
                .name("work")
                .type(OperationType.CHAINED_INVOKE)
                .subType(OperationSubType.CHAINED_INVOKE.getValue())
                .status(OperationStatus.SUCCEEDED)
                .chainedInvokeDetails(
                        ChainedInvokeDetails.builder().result("\"remote\"").build())
                .build();
        var context = createContext(List.of(op));

        var result = context.invokeAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        "other-fn",
                        "payload",
                        TypeToken.get(String.class),
                        InvokeConfig.builder().build())
                .get();

        assertEquals("remote", result);
    }

    @Test
    void waitForConditionReplaysFromCheckpointWithoutRunningCheck() {
        var op = Operation.builder()
                .id(HASHED_ID)
                .name("work")
                .type(OperationType.STEP)
                .subType(OperationSubType.WAIT_FOR_CONDITION.getValue())
                .status(OperationStatus.SUCCEEDED)
                .stepDetails(StepDetails.builder().result("\"ready\"").build())
                .build();
        var context = createContext(List.of(op));
        var runs = new AtomicInteger();

        var result = context.waitForConditionAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        (state, ctx) -> {
                            runs.incrementAndGet();
                            return WaitForConditionResult.stopPolling("new");
                        },
                        WaitForConditionConfig.<String>builder().build())
                .get();

        assertEquals("ready", result);
        assertEquals(0, runs.get());
    }

    @Test
    void childContextReplaysFromCheckpointWithoutRunningBody() {
        var context = createContext(
                List.of(completedContext(HASHED_ID, "work", OperationSubType.RUN_IN_CHILD_CONTEXT, "\"cached\"")));
        var runs = new AtomicInteger();

        var result = context.runInChildContextAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        child -> {
                            runs.incrementAndGet();
                            return "new";
                        },
                        RunInChildContextConfig.builder().build())
                .get();

        assertEquals("cached", result);
        assertEquals(0, runs.get());
    }

    // ---- acceptance 3: counter IDs of normal operations do not change ----

    @Test
    void explicitIdCallDoesNotAdvanceCounter() {
        var context = createContext(List.of());

        context.stepAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        ctx -> "a",
                        StepConfig.builder().build())
                .get();
        context.step("normal", String.class, ctx -> "b");

        // The first normal operation after an explicit-ID call still gets counter 1.
        assertNotNull(stored(TestUtils.hashOperationId("1")));
        assertNull(stored(TestUtils.hashOperationId("2")));
    }

    @Test
    void replayStillMatchesNormalOperationsAfterExplicitIdCall() {
        var context = createContext(List.of(
                completedStep(HASHED_ID, "work", "\"a\""),
                completedStep(TestUtils.hashOperationId("1"), "normal", "\"b\"")));

        var explicit = context.stepAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        ctx -> "x",
                        StepConfig.builder().build())
                .get();
        var normal = context.step("normal", String.class, ctx -> "y");

        assertEquals("a", explicit);
        assertEquals("b", normal);
    }

    // ---- acceptance 4: reverse completion order on first run, other order on replay ----

    @Test
    void reverseCompletionOrderReplaysToSameResults() throws Exception {
        var context = createContext(List.of());
        var releaseFirst = new CountDownLatch(1);
        var idA = "dag-1-DAG_NODE_T_a";
        var idB = "dag-1-DAG_NODE_T_b";

        var futureA = context.stepAsyncWithExplicitId(
                idA,
                "a",
                TypeToken.get(String.class),
                ctx -> {
                    try {
                        assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "A";
                },
                StepConfig.builder().build());
        var futureB = context.stepAsyncWithExplicitId(
                idB,
                "b",
                TypeToken.get(String.class),
                ctx -> {
                    releaseFirst.countDown();
                    return "B";
                },
                StepConfig.builder().build());

        // B finishes first, A second. Read in the order B, A.
        assertEquals("B", futureB.get());
        assertEquals("A", futureA.get());

        var firstRunOperations = new ArrayList<>(manager.getOperationsSnapshot());
        firstRunOperations.removeIf(op -> EXECUTION_OP_ID.equals(op.id()));
        var replayContext = createContext(firstRunOperations);
        var runs = new AtomicInteger();

        // Replay asks for A first, then B.
        var replayA = replayContext.stepAsyncWithExplicitId(
                idA,
                "a",
                TypeToken.get(String.class),
                ctx -> {
                    runs.incrementAndGet();
                    return "new";
                },
                StepConfig.builder().build());
        var replayB = replayContext.stepAsyncWithExplicitId(
                idB,
                "b",
                TypeToken.get(String.class),
                ctx -> {
                    runs.incrementAndGet();
                    return "new";
                },
                StepConfig.builder().build());

        assertEquals("A", replayA.get());
        assertEquals("B", replayB.get());
        assertEquals(0, runs.get());
    }

    // ---- acceptance 5: map and parallel containers ----

    @Test
    void mapContainerTakesExplicitIdAndItemsKeepCounterIds() {
        var context = createContext(List.of());

        var result = context.mapAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        List.of("x", "y"),
                        TypeToken.get(String.class),
                        (item, index, ctx) -> item + index,
                        MapConfig.builder().build())
                .get();

        assertEquals(List.of("x0", "y1"), result.results());
        var container = stored(HASHED_ID);
        assertNotNull(container);
        assertEquals(OperationSubType.MAP.getValue(), container.subType());
        assertEquals("work", container.name());
        for (var counter : List.of("1", "2")) {
            var item = stored(TestUtils.hashOperationId(HASHED_ID + "-" + counter));
            assertNotNull(item, "item " + counter);
            assertEquals(OperationSubType.MAP_ITERATION.getValue(), item.subType());
            assertEquals(HASHED_ID, sentParentId(item.id()));
        }
        // Item IDs match a native map whose container ID is the same.
        assertEquals(
                new OperationIdGenerator(HASHED_ID).nextOperationId(), TestUtils.hashOperationId(HASHED_ID + "-1"));
    }

    @Test
    void parallelContainerTakesExplicitIdAndBranchesKeepCounterIds() {
        var context = createContext(List.of());

        var parallel = context.parallelWithExplicitId(
                LOGICAL_ID, "work", ParallelConfig.builder().build());
        var branchA = parallel.branch("a", String.class, ctx -> "A");
        var branchB = parallel.branch("b", String.class, ctx -> "B");
        parallel.get();

        assertEquals("A", branchA.get());
        assertEquals("B", branchB.get());
        var container = stored(HASHED_ID);
        assertNotNull(container);
        assertEquals(OperationSubType.PARALLEL.getValue(), container.subType());
        for (var counter : List.of("1", "2")) {
            var branch = stored(TestUtils.hashOperationId(HASHED_ID + "-" + counter));
            assertNotNull(branch, "branch " + counter);
            assertEquals(OperationSubType.PARALLEL_BRANCH.getValue(), branch.subType());
            assertEquals(HASHED_ID, sentParentId(branch.id()));
        }
    }

    // ---- acceptance 6: callback two-level shape ----

    @Test
    void callbackTaskHasOuterContainerAndNativeInnerShape() {
        var context = createContext(List.of());

        var future = context.waitForCallbackAsyncWithExplicitId(
                LOGICAL_ID,
                "work",
                TypeToken.get(String.class),
                (callbackId, ctx) -> {},
                WaitForCallbackConfig.builder().build());
        assertThrows(SuspendExecutionException.class, future::get);

        var outer = stored(HASHED_ID);
        assertNotNull(outer);
        assertEquals(OperationType.CONTEXT, outer.type());
        assertEquals("Callback", outer.subType());
        assertEquals("work", outer.name());

        var innerId = TestUtils.hashOperationId(HASHED_ID + "-1");
        var inner = stored(innerId);
        assertNotNull(inner);
        assertEquals(OperationType.CONTEXT, inner.type());
        assertEquals(OperationSubType.WAIT_FOR_CALLBACK.getValue(), inner.subType());
        assertEquals("work", inner.name());
        assertEquals(HASHED_ID, sentParentId(inner.id()));

        var callback = stored(TestUtils.hashOperationId(innerId + "-1"));
        assertNotNull(callback);
        assertEquals(OperationType.CALLBACK, callback.type());
        assertNull(callback.name());
        assertEquals(innerId, sentParentId(callback.id()));

        var submitter = stored(TestUtils.hashOperationId(innerId + "-2"));
        assertNotNull(submitter);
        assertEquals(OperationType.STEP, submitter.type());
        assertNull(submitter.name());
        assertEquals(innerId, sentParentId(submitter.id()));
    }

    @Test
    void callbackTaskReplaysFromCompletedOuterContainer() {
        var context = createContext(List.of(completedOuterCallback()));
        var runs = new AtomicInteger();

        var result = context.waitForCallbackAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        (callbackId, ctx) -> runs.incrementAndGet(),
                        WaitForCallbackConfig.builder().build())
                .get();

        assertEquals("approved", result);
        assertEquals(0, runs.get());
    }

    private static Operation completedOuterCallback() {
        return Operation.builder()
                .id(HASHED_ID)
                .name("work")
                .type(OperationType.CONTEXT)
                .subType("Callback")
                .status(OperationStatus.SUCCEEDED)
                .contextDetails(ContextDetails.builder().result("\"approved\"").build())
                .build();
    }

    // ---- acceptance 4 (replay checks): name, type and sub-type still validated ----

    @Test
    void replayChecksNameForExplicitIdOperation() {
        var context = createContext(List.of(completedStep(HASHED_ID, "other-name", "\"cached\"")));

        assertThrows(
                NonDeterministicExecutionException.class,
                () -> context.stepAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        ctx -> "x",
                        StepConfig.builder().build()));
    }

    @Test
    void replayChecksTypeForExplicitIdOperation() {
        var context = createContext(List.of(completedStep(HASHED_ID, "work", "\"cached\"")));

        assertThrows(
                NonDeterministicExecutionException.class,
                () -> context.waitAsyncWithExplicitId(LOGICAL_ID, "work", Duration.ofSeconds(1)));
    }

    @Test
    void replayChecksSubTypeForCallbackContainer() {
        // A plain child context was checkpointed under the ID; a callback task must not accept it.
        var context = createContext(
                List.of(completedContext(HASHED_ID, "work", OperationSubType.RUN_IN_CHILD_CONTEXT, "\"cached\"")));

        assertThrows(
                NonDeterministicExecutionException.class,
                () -> context.waitForCallbackAsyncWithExplicitId(
                        LOGICAL_ID,
                        "work",
                        TypeToken.get(String.class),
                        (callbackId, ctx) -> {},
                        WaitForCallbackConfig.builder().build()));
    }

    // ---- native paths are unchanged ----

    @Test
    void nativeCallbackCreateIsStillCounterBased() {
        var context = createContext(List.of());

        var callback = context.createCallback(
                "cb", String.class, CallbackConfig.builder().build());

        assertNotNull(callback.callbackId());
        assertNotNull(stored(TestUtils.hashOperationId("1")));
        assertFalse(manager.getOperationsSnapshot().stream()
                .anyMatch(op -> "Callback".equals(op.subType()) && op.type() == OperationType.CONTEXT));
    }
}
