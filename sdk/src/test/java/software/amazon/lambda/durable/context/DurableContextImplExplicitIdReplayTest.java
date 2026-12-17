// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;
import org.slf4j.Logger;
import software.amazon.awssdk.services.lambda.model.CheckpointUpdatedExecutionState;
import software.amazon.awssdk.services.lambda.model.ExecutionDetails;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.TestUtils;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.execution.DurableExecutor;
import software.amazon.lambda.durable.model.DurableExecutionInput;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.plugin.DurableExecutionPlugin;
import software.amazon.lambda.durable.plugin.InvocationEndInfo;
import software.amazon.lambda.durable.plugin.InvocationInfo;
import software.amazon.lambda.durable.plugin.OperationEndInfo;
import software.amazon.lambda.durable.plugin.OperationInfo;

/** Replay-state tests for the package-private explicit-ID path. */
@Timeout(15)
class DurableContextImplExplicitIdReplayTest {
    private static final String EXECUTION_OP_ID = "20dae574-53da-37a1-bfd5-b0e2e6ec715d";
    private static final String EXECUTION_ARN =
            "arn:aws:lambda:us-east-1:123456789012:function:test/durable-execution/exec-name/" + EXECUTION_OP_ID;
    private static final Instant EXECUTION_START_TIME = Instant.parse("2026-08-15T00:00:00Z");
    private static final String STEP_LOGICAL_ID = "explicit-step";
    private static final String WAIT_LOGICAL_ID = "explicit-wait";
    private static final String STEP_ID = TestUtils.hashOperationId(STEP_LOGICAL_ID);

    @Test
    void explicitOnlyContextReplaysWithSuppressedLogsAndReplayLifecycleFlags() {
        var logger = Mockito.mock(Logger.class);
        var plugins = new ArrayList<RecordingPlugin>();
        var snapshot = new AtomicReference<List<Operation>>();
        var stepRuns = new AtomicInteger();
        var config = DurableConfig.builder()
                .withDurableExecutionClient(TestUtils.createMockClient())
                .withPlugins(info -> {
                    var plugin = new RecordingPlugin();
                    plugins.add(plugin);
                    return plugin;
                })
                .build();

        var firstOutput = DurableExecutor.execute(
                input(List.of(), List.of()),
                null,
                TypeToken.get(String.class),
                (input, context) -> runExplicitOperations(context, logger, snapshot, stepRuns),
                config);
        assertEquals(
                ExecutionStatus.PENDING,
                firstOutput.status(),
                () -> firstOutput.error() == null
                        ? "no error"
                        : firstOutput.error().errorType() + ": "
                                + firstOutput.error().errorMessage());
        assertEquals(1, stepRuns.get());
        Mockito.verify(logger, Mockito.times(1)).info(Mockito.eq("handler"), Mockito.any(Object[].class));

        var secondOutput = DurableExecutor.execute(
                input(snapshot.get(), List.of(STEP_ID)),
                null,
                TypeToken.get(String.class),
                (input, context) -> runExplicitOperations(context, logger, snapshot, stepRuns),
                config);

        assertEquals(ExecutionStatus.PENDING, secondOutput.status());
        assertEquals(1, stepRuns.get(), "the checkpointed step body must not run again");
        Mockito.verify(logger, Mockito.times(1)).info(Mockito.eq("handler"), Mockito.any(Object[].class));
        assertEquals(2, plugins.size());
        assertTrue(plugins.get(0).invocationStarts.get(0).isFirstInvocation());
        assertFalse(plugins.get(1).invocationStarts.get(0).isFirstInvocation());

        var firstWaitStart = findOperation(plugins.get(0).operationStarts, "wait");
        var replayWaitStart = findOperation(plugins.get(1).operationStarts, "wait");
        assertFalse(firstWaitStart.isReplay());
        assertTrue(replayWaitStart.isReplay());

        var replayStepEnd = findOperationEnd(plugins.get(1).operationEnds, "step");
        assertTrue(replayStepEnd.isReplay());
    }

    private static String runExplicitOperations(
            DurableContext context, Logger logger, AtomicReference<List<Operation>> snapshot, AtomicInteger stepRuns) {
        var durableContext = (DurableContextImpl) context;
        durableContext.getLogger(logger).info("handler");
        var result = durableContext
                .stepAsyncWithExplicitId(
                        STEP_LOGICAL_ID,
                        "step",
                        TypeToken.get(String.class),
                        stepContext -> {
                            stepRuns.incrementAndGet();
                            return "done";
                        },
                        StepConfig.builder().build())
                .get();
        var wait = durableContext.waitAsyncWithExplicitId(WAIT_LOGICAL_ID, "wait", Duration.ofMinutes(5));
        snapshot.compareAndSet(
                null,
                durableContext.getExecutionManager().getOperationsSnapshot().stream()
                        .filter(operation -> !EXECUTION_OP_ID.equals(operation.id()))
                        .toList());
        wait.get();
        return result;
    }

    private static OperationInfo findOperation(List<OperationInfo> operations, String name) {
        return operations.stream()
                .filter(operation -> name.equals(operation.name()))
                .findFirst()
                .orElseThrow();
    }

    private static OperationEndInfo findOperationEnd(List<OperationEndInfo> operations, String name) {
        return operations.stream()
                .filter(operation -> name.equals(operation.name()))
                .findFirst()
                .orElseThrow();
    }

    private static DurableExecutionInput input(List<Operation> operations, List<String> updatedOperationIds) {
        var allOperations = new ArrayList<Operation>();
        allOperations.add(executionOperation());
        allOperations.addAll(operations);
        return new DurableExecutionInput(
                EXECUTION_ARN,
                "test-token",
                CheckpointUpdatedExecutionState.builder()
                        .operations(allOperations)
                        .build(),
                updatedOperationIds);
    }

    private static Operation executionOperation() {
        return Operation.builder()
                .id(EXECUTION_OP_ID)
                .type(OperationType.EXECUTION)
                .status(OperationStatus.STARTED)
                .startTimestamp(EXECUTION_START_TIME)
                .executionDetails(
                        ExecutionDetails.builder().inputPayload("\"input\"").build())
                .build();
    }

    private static final class RecordingPlugin implements DurableExecutionPlugin {
        private final List<InvocationInfo> invocationStarts = new ArrayList<>();
        private final List<InvocationEndInfo> invocationEnds = new ArrayList<>();
        private final List<OperationInfo> operationStarts = new ArrayList<>();
        private final List<OperationEndInfo> operationEnds = new ArrayList<>();

        @Override
        public void onInvocationStart(InvocationInfo info) {
            invocationStarts.add(info);
        }

        @Override
        public void onInvocationEnd(InvocationEndInfo info) {
            invocationEnds.add(info);
        }

        @Override
        public void onOperationStart(OperationInfo info) {
            operationStarts.add(info);
        }

        @Override
        public void onOperationEnd(OperationEndInfo info) {
            operationEnds.add(info);
        }
    }
}
