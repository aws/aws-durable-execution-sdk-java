// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambda.model.CheckpointUpdatedExecutionState;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.RunInChildContextConfig;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.OperationIdGenerator;
import software.amazon.lambda.durable.execution.ThreadContext;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.model.DurableExecutionInput;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.serde.JacksonSerDes;
import software.amazon.lambda.durable.serde.SerDes;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;
import software.amazon.lambda.durable.testing.local.LocalMemoryExecutionClient;

/** Verifies that DAG task IDs use the DAG container's logical, pre-hash ID. */
class DagLogicalIdIntegrationTest {
    private static final String EXECUTION_OP_ID = "20dae574-53da-37a1-bfd5-b0e2e6ec715d";
    private static final String EXECUTION_ARN = "arn:aws:lambda:us-east-1:123456789012:function:test/durable-execution/"
            + "349beff4-a89d-4bc8-a56f-af7a8af67a5f/" + EXECUTION_OP_ID;
    private static final Operation EXECUTION_OP = Operation.builder()
            .id(EXECUTION_OP_ID)
            .type(OperationType.EXECUTION)
            .status(OperationStatus.STARTED)
            .build();

    private TaskHandle<String> firstRootDagHandle() {
        var handle = new AtomicReference<TaskHandle<String>>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            try {
                ((DurableContextImpl) context)
                        .dag("my-dag", d -> handle.set(d.step("a", String.class, (deps, ctx) -> "v")));
            } catch (UnsupportedOperationException expected) {
                // A valid DAG fails as not implemented after registration.
                // The scheduler is not implemented yet.
            }
            return "done";
        });
        var result = runner.run("x");
        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        return handle.get();
    }

    @Test
    void firstRootDagTaskUsesLogicalDagId() {
        var handle = firstRootDagHandle();

        assertEquals("1-DAG_NODE_T_a", handle.taskId());
        assertEquals(OperationIdGenerator.hashOperationId("1-DAG_NODE_T_a"), handle.operationId());
    }

    private static void registerIgnoringNotImplemented(DurableContext ctx, AtomicReference<TaskHandle<String>> handle) {
        try {
            ((DurableContextImpl) ctx).dag("nested-dag", d -> handle.set(d.step("a", String.class, (deps, c) -> "v")));
        } catch (UnsupportedOperationException expected) {
            // A valid DAG fails as not implemented after registration.
        }
    }

    private void assertTaskId(String expectedLogicalId, AtomicReference<TaskHandle<String>> handle) {
        assertEquals(expectedLogicalId, handle.get().taskId());
        assertEquals(
                OperationIdGenerator.hashOperationId(expectedLogicalId),
                handle.get().operationId());
    }

    @Test
    void dagInChildContextUsesLogicalDagId() {
        var handle = new AtomicReference<TaskHandle<String>>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            context.runInChildContext("outer", String.class, child -> {
                registerIgnoringNotImplemented(child, handle);
                return "v";
            });
            return "done";
        });

        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());

        assertTaskId("1-1-DAG_NODE_T_a", handle);
    }

    @Test
    void dagInMapItemUsesLogicalDagId() {
        var handle = new AtomicReference<TaskHandle<String>>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            context.map("items", List.of("x"), String.class, (item, index, child) -> {
                registerIgnoringNotImplemented(child, handle);
                return "v";
            });
            return "done";
        });

        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());

        assertTaskId("1-1-1-DAG_NODE_T_a", handle);
    }

    @Test
    void dagInParallelBranchUsesLogicalDagId() {
        var handle = new AtomicReference<TaskHandle<String>>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            var parallel = context.parallel("branches");
            try (parallel) {
                parallel.branch("only", String.class, child -> {
                    registerIgnoringNotImplemented(child, handle);
                    return "v";
                });
            }
            parallel.get();
            return "done";
        });

        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());

        assertTaskId("1-1-1-DAG_NODE_T_a", handle);
    }

    /** Counts serialize calls, so a test can see that the step used this SerDes from its {@link StepConfig}. */
    private static final class CountingSerDes implements SerDes {
        private final SerDes delegate = new JacksonSerDes();
        private final AtomicInteger serializeCalls = new AtomicInteger();

        @Override
        public String serialize(Object value) {
            serializeCalls.incrementAndGet();
            return delegate.serialize(value);
        }

        @Override
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            return delegate.deserialize(data, typeToken);
        }
    }

    @Test
    void taskStartPassesDepsAndConfigAndHashesTheLogicalIdOnce() {
        var serDes = new CountingSerDes();
        var source = new AtomicReference<TaskHandle<String>>();
        var reader = new AtomicReference<TaskHandle<String>>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            try {
                ((DurableContextImpl) context).dag("my-dag", d -> {
                    source.set(d.step("a", String.class, (deps, ctx) -> "unused"));
                    reader.set(d.step(
                                    "b",
                                    String.class,
                                    (deps, ctx) ->
                                            "got-" + deps.get(source.get()).orElse("none"),
                                    StepConfig.builder().serDes(serDes).build())
                            .reads(source.get()));
                });
            } catch (UnsupportedOperationException expected) {
                // A valid DAG fails as not implemented after registration.
            }
            return "done";
        });
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        var handle = reader.get();

        var client = new LocalMemoryExecutionClient();
        var config = DurableConfig.builder().withDurableExecutionClient(client).build();
        var manager = new ExecutionManager(
                new DurableExecutionInput(
                        EXECUTION_ARN,
                        "token",
                        CheckpointUpdatedExecutionState.builder()
                                .operations(EXECUTION_OP)
                                .build()),
                config,
                null);
        var context = DurableContextImpl.createRootContext(manager, config, null);
        manager.registerActiveThread(null);
        manager.setCurrentThreadContext(new ThreadContext(null, ThreadType.CONTEXT));
        int callsBeforeStart = serDes.serializeCalls.get();

        var result = handle.start(context, new Deps(Map.of(source.get(), "dep-value")))
                .get();

        assertEquals("got-dep-value", result, "the step must receive the resolved deps");
        assertTrue(serDes.serializeCalls.get() > callsBeforeStart, "the step must use the SerDes from its StepConfig");
        var operationIds = client.getAllOperations().stream().map(Operation::id).collect(Collectors.toSet());
        assertEquals("1-DAG_NODE_T_b", handle.taskId());
        assertTrue(operationIds.contains(handle.operationId()));
        assertFalse(
                operationIds.contains(OperationIdGenerator.hashOperationId(handle.operationId())),
                "the logical task ID must be hashed once, not twice");
    }

    @Test
    void childContextsKeepTheirLogicalIdOnBothPaths() {
        var counterLogical = new AtomicReference<String>();
        var counterOperation = new AtomicReference<String>();
        var explicitLogical = new AtomicReference<String>();
        var explicitOperation = new AtomicReference<String>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            var impl = (DurableContextImpl) context;
            impl.runInChildContextAsync(
                            "counter",
                            TypeToken.get(Void.class),
                            child -> {
                                counterLogical.set(((DurableContextImpl) child).getLogicalContextId());
                                counterOperation.set(child.getContextId());
                                return null;
                            },
                            RunInChildContextConfig.builder().build())
                    .get();
            impl.runInChildContextAsyncWithExplicitId(
                            "1-DAG_NODE_T_a",
                            "explicit",
                            TypeToken.get(Void.class),
                            child -> {
                                explicitLogical.set(((DurableContextImpl) child).getLogicalContextId());
                                explicitOperation.set(child.getContextId());
                                return null;
                            },
                            RunInChildContextConfig.builder().build())
                    .get();
            return "done";
        });

        var result = runner.run("x");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals("1", counterLogical.get());
        assertEquals(OperationIdGenerator.hashOperationId("1"), counterOperation.get());
        assertEquals("1-DAG_NODE_T_a", explicitLogical.get());
        assertEquals(OperationIdGenerator.hashOperationId("1-DAG_NODE_T_a"), explicitOperation.get());
    }
}
