// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.lambda.model.CheckpointUpdatedExecutionState;
import software.amazon.awssdk.services.lambda.model.ContextDetails;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.TestUtils;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.DagConfig;
import software.amazon.lambda.durable.exception.ChildContextFailedException;
import software.amazon.lambda.durable.exception.DagCycleException;
import software.amazon.lambda.durable.exception.DagDuplicateTaskException;
import software.amazon.lambda.durable.exception.DagForeignDependencyException;
import software.amazon.lambda.durable.exception.DagInvalidTaskNameException;
import software.amazon.lambda.durable.exception.DagRegistrationClosedException;
import software.amazon.lambda.durable.exception.DurableOperationException;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.OperationIdGenerator;
import software.amazon.lambda.durable.execution.ThreadContext;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.model.DurableExecutionInput;

/** Tests DAG registration, its errors, and late registration. */
class DagRegistrationTest {
    private static final String EXECUTION_OP_ID = "20dae574-53da-37a1-bfd5-b0e2e6ec715d";
    private static final String EXECUTION_ARN = "arn:aws:lambda:us-east-1:123456789012:function:test/durable-execution/"
            + "349beff4-a89d-4bc8-a56f-af7a8af67a5f/" + EXECUTION_OP_ID;
    private static final Operation EXECUTION_OP = Operation.builder()
            .id(EXECUTION_OP_ID)
            .type(OperationType.EXECUTION)
            .status(OperationStatus.STARTED)
            .build();

    private DurableContextImpl createContext(List<Operation> initialOperations) {
        var operations = new ArrayList<Operation>(List.of(EXECUTION_OP));
        operations.addAll(initialOperations);
        var state =
                CheckpointUpdatedExecutionState.builder().operations(operations).build();
        var manager = new ExecutionManager(
                new DurableExecutionInput(EXECUTION_ARN, "test-token", state),
                DurableConfig.builder()
                        .withDurableExecutionClient(TestUtils.createMockClient())
                        .build(),
                null);
        var context = DurableContextImpl.createRootContext(
                manager, DurableConfig.builder().build(), null);
        manager.registerActiveThread(null);
        manager.setCurrentThreadContext(new ThreadContext(null, ThreadType.CONTEXT));
        return context;
    }

    private static DagContext newDag() {
        return new DagContext("dag-id", "dag");
    }

    // ---- registration errors, live ----

    @Test
    void invalidNamesAreRejected() {
        var d = newDag();
        for (var name : new String[] {null, "", "has space", "dash-name", "x".repeat(101), "a_DAG_NODE_T_b"}) {
            assertThrows(
                    DagInvalidTaskNameException.class, () -> d.step(name, String.class, (deps, ctx) -> "v"), "" + name);
        }
        assertNotNull(d.step("x".repeat(100), String.class, (deps, ctx) -> "v"));
        assertNotNull(d.step("Ok_name1", String.class, (deps, ctx) -> "v"));
    }

    @Test
    void duplicateNameIsRejected() {
        var d = newDag();
        d.step("a", String.class, (deps, ctx) -> "v");
        assertThrows(DagDuplicateTaskException.class, () -> d.step("a", String.class, (deps, ctx) -> "w"));
    }

    @Test
    void firstRegistrationErrorIsKept() {
        var d = newDag();
        d.step("a", String.class, (deps, ctx) -> "v");
        var first = assertThrows(
                DagInvalidTaskNameException.class, () -> d.step("bad name", String.class, (deps, ctx) -> "v"));
        assertThrows(DagDuplicateTaskException.class, () -> d.step("a", String.class, (deps, ctx) -> "w"));

        var thrown = assertThrows(DagInvalidTaskNameException.class, d::throwIfRegistrationFailed);

        assertSame(first, thrown);
    }

    @Test
    void handleOfAnotherDagIsForeign() {
        var other = newDag().step("a", String.class, (deps, ctx) -> "v");
        var b = newDag().step("b", String.class, (deps, ctx) -> "v");
        var first = assertThrows(DagForeignDependencyException.class, () -> b.reads(other));
        assertThrows(DagForeignDependencyException.class, () -> b.after(other));
        assertSame(first, assertThrows(DagForeignDependencyException.class, b.owner()::throwIfRegistrationFailed));
    }

    @Test
    void cyclesAreRejectedIncludingLateEdges() {
        var d = newDag();
        var a = d.step("a", String.class, (deps, ctx) -> "v");
        var b = d.step("b", String.class, (deps, ctx) -> "v").reads(a);
        d.validateAcyclic();
        a.after(b);
        assertThrows(DagCycleException.class, d::validateAcyclic);
    }

    @Test
    @Timeout(10)
    void cycleValidationSkipsCompletedTasks() {
        // Each diamond doubles the paths to the next task. The completed-task return
        // visits each task once. Removing it makes this validation exceed the timeout.
        var d = newDag();
        var previous = d.step("a0", String.class, (deps, ctx) -> "v");
        for (var i = 0; i < 30; i++) {
            var left = d.step("b" + i, String.class, (deps, ctx) -> "v").reads(previous);
            var right = d.step("c" + i, String.class, (deps, ctx) -> "v").reads(previous);
            previous = d.step("a" + (i + 1), String.class, (deps, ctx) -> "v").reads(left, right);
        }

        d.validateAcyclic();
    }

    @Test
    @Timeout(30)
    void deepDependencyChainDoesNotOverflowTheStack() {
        // All handles exist before any edge, so the first traversal follows the whole chain. A recursive search
        // overflows the thread stack here. The explicit stack does not.
        var chainLength = 20_000;
        var d = newDag();
        var handles = new ArrayList<TaskHandle<String>>();
        for (var i = 0; i < chainLength; i++) {
            handles.add(d.step("t" + i, String.class, (deps, ctx) -> "v"));
        }
        for (var i = 0; i < chainLength - 1; i++) {
            handles.get(i).after(handles.get(i + 1));
        }

        d.validateAcyclic();

        handles.get(chainLength - 1).after(handles.get(0));
        assertThrows(DagCycleException.class, d::validateAcyclic);
    }

    @Test
    void selfDependencyIsACycle() {
        var d = newDag();
        var a = d.step("a", String.class, (deps, ctx) -> "v");
        a.reads(a);
        assertThrows(DagCycleException.class, d::validateAcyclic);
    }

    @Test
    void taskIdDependsOnDagAndNameOnly() {
        var first = new DagContext("dag-id", "dag");
        var second = new DagContext("dag-id", "dag");
        var a1 = first.step("a", String.class, (deps, ctx) -> "v");
        first.step("b", String.class, (deps, ctx) -> "v");
        second.step("b", String.class, (deps, ctx) -> "v");
        var a2 = second.step("a", String.class, (deps, ctx) -> "v");
        assertEquals("dag-id-DAG_NODE_T_a", a1.taskId());
        assertEquals(a1.taskId(), a2.taskId());
        assertFalse(new DagContext("other", "dag")
                .step("a", String.class, (deps, ctx) -> "v")
                .taskId()
                .equals(a1.taskId()));
    }

    @Test
    void taskIdsUseLogicalDagIdWhileErrorsUseOperationId() {
        var d = new DagContext("1", "hashed-dag-id", "dag");
        var a = d.step("a", String.class, (deps, ctx) -> "v");

        assertEquals("1-DAG_NODE_T_a", a.taskId());
        assertEquals(OperationIdGenerator.hashOperationId("1-DAG_NODE_T_a"), a.operationId());

        var duplicate =
                assertThrows(DagDuplicateTaskException.class, () -> d.step("a", String.class, (deps, ctx) -> "w"));
        assertEquals("hashed-dag-id", duplicate.getOperationId());
    }

    @Test
    void depsTypesFlowIntoTheCallback() {
        var d = newDag();
        var fetch = d.step("fetch", Integer.class, (deps, ctx) -> 10);
        var generic = d.step("generic", new TypeToken<List<String>>() {}, (deps, ctx) -> List.of("x"));
        var doubled = d.step("doubled", Integer.class, (deps, ctx) -> {
                    Optional<Integer> value = deps.get(fetch);
                    Optional<List<String>> list = deps.get(generic);
                    return value.orElseThrow() * 2 + list.orElseThrow().size();
                })
                .reads(fetch, generic);
        assertNotNull(doubled);
        assertEquals(Optional.of(10), new Deps(Map.of(fetch, 10)).get(fetch));
        assertEquals(Optional.empty(), new Deps(Map.of()).get(fetch));
    }

    @Test
    void depsAcceptsNullResult() {
        var d = newDag();
        var task = d.step("void", Void.class, (deps, ctx) -> null);
        var results = new HashMap<TaskHandle<?>, Object>();
        results.put(task, null);

        assertEquals(Optional.empty(), new Deps(results).get(task));
    }

    // ---- the dag entry point: errors fail the DAG and rebuild from the checkpoint ----

    private static Stream<Class<? extends DurableOperationException>> dagErrors() {
        return Stream.of(
                DagInvalidTaskNameException.class,
                DagDuplicateTaskException.class,
                DagForeignDependencyException.class,
                DagCycleException.class,
                DagRegistrationClosedException.class);
    }

    @ParameterizedTest
    @MethodSource("dagErrors")
    void registrationErrorRebuildsFromTheCheckpoint(Class<? extends DurableOperationException> error) {
        var failed = Operation.builder()
                .id(OperationIdGenerator.hashOperationId("1"))
                .name("my-dag")
                .type(OperationType.CONTEXT)
                .subType("Dag")
                .status(OperationStatus.FAILED)
                .contextDetails(ContextDetails.builder()
                        .error(ErrorObject.builder()
                                .errorType(error.getName())
                                .errorMessage("checkpointed message")
                                .build())
                        .build())
                .build();
        var context = createContext(List.of(failed));
        var ran = new ArrayList<String>();

        var thrown = assertThrows(error, () -> context.dag("my-dag", d -> ran.add("registered")));

        assertEquals("checkpointed message", thrown.getMessage());
        assertEquals(List.of(), ran, "a failed DAG replays without running register");
    }

    @Test
    void dagConfigOverloadRebuildsTheSameError() {
        var failed = Operation.builder()
                .id(OperationIdGenerator.hashOperationId("1"))
                .name("my-dag")
                .type(OperationType.CONTEXT)
                .subType("Dag")
                .status(OperationStatus.FAILED)
                .contextDetails(ContextDetails.builder()
                        .error(ErrorObject.builder()
                                .errorType(DagInvalidTaskNameException.class.getName())
                                .errorMessage("checkpointed message")
                                .build())
                        .build())
                .build();
        var context = createContext(List.of(failed));
        var config = DagConfig.builder().maxConcurrency(2).build();

        var thrown = assertThrows(DagInvalidTaskNameException.class, () -> context.dag("my-dag", d -> {}, config));

        assertEquals("checkpointed message", thrown.getMessage());
    }

    @Test
    void failedDagWithoutErrorObjectFallsBackToChildContextFailure() {
        var failed = Operation.builder()
                .id(OperationIdGenerator.hashOperationId("1"))
                .name("my-dag")
                .type(OperationType.CONTEXT)
                .subType("Dag")
                .status(OperationStatus.FAILED)
                .contextDetails(ContextDetails.builder().build())
                .build();
        var context = createContext(List.of(failed));

        var thrown = assertThrows(ChildContextFailedException.class, () -> context.dag("my-dag", d -> {}));

        assertEquals("Child context failed without an error", thrown.getMessage());
    }

    @Test
    void unknownCheckpointedErrorFallsBackToChildContextFailure() {
        var failed = Operation.builder()
                .id(OperationIdGenerator.hashOperationId("1"))
                .name("my-dag")
                .type(OperationType.CONTEXT)
                .subType("Dag")
                .status(OperationStatus.FAILED)
                .contextDetails(ContextDetails.builder()
                        .error(ErrorObject.builder()
                                .errorType("no.such.Error")
                                .errorMessage("m")
                                .build())
                        .build())
                .build();
        var context = createContext(List.of(failed));
        assertThrows(ChildContextFailedException.class, () -> context.dag("my-dag", d -> {}));
    }

    // ---- null argument validation ----

    @Test
    void dagRejectsNullRegisterCallback() {
        var context = createContext(List.of());

        var thrown = assertThrows(NullPointerException.class, () -> context.dag("my-dag", null));

        assertEquals("register cannot be null", thrown.getMessage());
    }

    @Test
    void dagRejectsNullConfig() {
        var context = createContext(List.of());

        var thrown = assertThrows(NullPointerException.class, () -> context.dag("my-dag", d -> {}, null));

        assertEquals("config cannot be null", thrown.getMessage());
    }

    @Test
    void handleMethodsAfterRegistrationReturnsThrow() {
        var d = newDag();
        var a = d.step("a", String.class, (deps, ctx) -> "v");
        d.close();
        var first = assertThrows(DagRegistrationClosedException.class, () -> a.after());
        assertThrows(DagRegistrationClosedException.class, () -> a.reads());
        assertThrows(DagRegistrationClosedException.class, () -> a.triggerRule(TriggerRule.ALL_SUCCESS));
        assertThrows(DagRegistrationClosedException.class, () -> a.runIf(deps -> true));
        assertSame(first, assertThrows(DagRegistrationClosedException.class, d::throwIfRegistrationFailed));
    }

    // ---- exports ----

    @Test
    void internalEntryPointsAreNotPublic() {
        var publicMethodNames = Stream.of(DagContext.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertEquals(Set.of("step"), publicMethodNames);

        for (var name : List.of("task", "close", "checkOpenAndOwned", "throwIfRegistrationFailed", "validateAcyclic")) {
            var method = Stream.of(DagContext.class.getDeclaredMethods())
                    .filter(candidate -> candidate.getName().equals(name))
                    .findFirst();
            assertTrue(method.isPresent(), name);
            assertFalse(Modifier.isPublic(method.get().getModifiers()), name);
        }
        assertFalse(Modifier.isPublic(TaskStarter.class.getModifiers()));

        var entryPoints = Stream.of(DurableContextImpl.class.getDeclaredMethods())
                .filter(method ->
                        method.getName().equals("dag") || method.getName().equals("getLogicalContextId"))
                .collect(Collectors.toList());
        assertEquals(3, entryPoints.size());
        for (var method : entryPoints) {
            assertFalse(Modifier.isPublic(method.getModifiers()), method.getName());
        }

        for (var method : DurableContext.class.getMethods()) {
            assertFalse(method.getName().equals("dag"));
        }
        assertInstanceOf(DurableContext.class, createContext(List.of()));
    }
}
