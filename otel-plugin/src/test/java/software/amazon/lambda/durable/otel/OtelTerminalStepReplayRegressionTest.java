// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.otel;

import static org.junit.jupiter.api.Assertions.*;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.lambda.model.CheckpointDurableExecutionResponse;
import software.amazon.awssdk.services.lambda.model.CheckpointUpdatedExecutionState;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.ExecutionDetails;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationAction;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.awssdk.services.lambda.model.OperationUpdate;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.config.WaitForConditionConfig;
import software.amazon.lambda.durable.exception.UnrecoverableDurableExecutionException;
import software.amazon.lambda.durable.execution.DurableExecutor;
import software.amazon.lambda.durable.model.DurableExecutionInput;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.model.WaitForConditionResult;
import software.amazon.lambda.durable.retry.RetryStrategies;
import software.amazon.lambda.durable.testing.local.LocalMemoryExecutionClient;

/**
 * Regression tests verifying that replaying an already-terminal {@code STEP} (even when listed in
 * {@code UpdatedOperationIds} after an invocation retry) does not export an additional operation or attempt span in
 * either OTel view.
 *
 * <p>Uses {@link LocalMemoryExecutionClient} for checkpoint persistence and wait advancement, and constructs explicit
 * {@link DurableExecutionInput} instances to model {@code UpdatedOperationIds} retention across failed invocations.
 */
class OtelTerminalStepReplayRegressionTest {

    private static final String EXEC_OP_ID = "exec-op-857-reg";
    private static final String EXEC_ARN =
            "arn:aws:lambda:us-east-1:123456789012:function:test:$LATEST/durable-execution/exec-857-reg/" + EXEC_OP_ID;
    private static final Instant BASE_TIME = Instant.parse("2026-10-30T12:00:00Z");

    private InMemorySpanExporter spanExporter;
    private LocalMemoryExecutionClient client;
    private int tokenSeq;

    @BeforeEach
    void setUp() {
        DeterministicIdGenerator.clearSharedStateForTest();
        DurableSamplingDecision.clearSharedStateForTest();
        OtelPluginAutoConfigurationState.resetInstalledForTest();
        spanExporter = InMemorySpanExporter.create();
        client = new LocalMemoryExecutionClient();
        tokenSeq = 0;
    }

    @AfterEach
    void tearDown() {
        GlobalOpenTelemetry.resetForTest();
        DeterministicIdGenerator.clearSharedStateForTest();
        DurableSamplingDecision.clearSharedStateForTest();
        OtelPluginAutoConfigurationState.resetInstalledForTest();
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void succeededStepThenInvocationFailureAndRetry_exportsStepSpanOnce(OtelPlugin.Mode mode) {
        var config = buildConfig(mode);
        var stepExecutions = new AtomicInteger();
        var invocations = new AtomicInteger();

        assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(List.of()),
                        (input, ctx) -> runSimpleStepAndFailFirstInvocation(ctx, stepExecutions, invocations),
                        config));

        var stepOp = requireUniqueOperationByName("work");
        assertEquals(OperationStatus.SUCCEEDED, stepOp.status());
        var afterFirstInvocation = snapshotSpans();
        assertStepExportedOnce(afterFirstInvocation, stepOp.id(), StatusCode.OK);

        var retryInput = buildInput(List.of(stepOp.id()));
        var output = execute(
                retryInput,
                (input, ctx) -> runSimpleStepAndFailFirstInvocation(ctx, stepExecutions, invocations),
                config);

        assertEquals(ExecutionStatus.SUCCEEDED, output.status());
        assertEquals("\"ok-done\"", output.result());
        assertEquals(1, stepExecutions.get(), "Step body must execute once");
        assertEquals(2, invocations.get());

        var allSpans = snapshotSpans();
        var retrySpans = allSpans.subList(afterFirstInvocation.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(retrySpans, stepOp.id());
        assertStepExportedOnce(allSpans, stepOp.id(), StatusCode.OK);
        assertEquals(1, spansNamed(allSpans, "Workflow").size());
        assertEquals(2, spansNamed(allSpans, "Invocation").size());
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void failedStepThenInvocationFailureAndRetry_exportsStepSpanOnce(OtelPlugin.Mode mode) {
        var config = buildConfig(mode);
        var stepExecutions = new AtomicInteger();
        var invocations = new AtomicInteger();
        var noRetry = StepConfig.builder()
                .retryStrategy(RetryStrategies.Presets.NO_RETRY)
                .build();

        assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(List.of()),
                        (input, ctx) -> runFailingStepAndFailFirstInvocation(ctx, stepExecutions, invocations, noRetry),
                        config));

        var stepOp = requireUniqueOperationByName("failing-step");
        assertEquals(OperationStatus.FAILED, stepOp.status());
        var afterFirstInvocation = snapshotSpans();
        assertStepExportedOnce(afterFirstInvocation, stepOp.id(), StatusCode.ERROR);

        var retryInput = buildInput(List.of(stepOp.id()));
        var output = execute(
                retryInput,
                (input, ctx) -> runFailingStepAndFailFirstInvocation(ctx, stepExecutions, invocations, noRetry),
                config);

        assertEquals(ExecutionStatus.SUCCEEDED, output.status());
        assertEquals("\"recovered:boom\"", output.result());
        assertEquals(1, stepExecutions.get(), "Failed step body must execute once");

        var allSpans = snapshotSpans();
        var retrySpans = allSpans.subList(afterFirstInvocation.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(retrySpans, stepOp.id());
        assertStepExportedOnce(allSpans, stepOp.id(), StatusCode.ERROR);
        assertEquals(1, spansNamed(allSpans, "Workflow").size());
        assertEquals(2, spansNamed(allSpans, "Invocation").size());
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void ordinarySuspensionAndResume_preservesStepAndWaitTelemetry(OtelPlugin.Mode mode) {
        var config = buildConfig(mode);

        var out1 = execute(
                buildInput(List.of()),
                (input, ctx) -> {
                    ctx.step("before-wait", String.class, stepCtx -> "a");
                    ctx.wait("pause", Duration.ofSeconds(5));
                    return "done";
                },
                config);
        assertEquals(ExecutionStatus.PENDING, out1.status());

        assertTrue(client.advanceTime());
        var stepOp = requireUniqueOperationByName("before-wait");
        var waitOp = requireUniqueOperationByName("pause");
        var resumeInput = buildInput(client.getUpdatedOperationIdsSinceLastInvocation());
        assertEquals(List.of(waitOp.id()), resumeInput.updatedOperationIds());

        var out2 = execute(
                resumeInput,
                (input, ctx) -> {
                    ctx.step("before-wait", String.class, stepCtx -> "a");
                    ctx.wait("pause", Duration.ofSeconds(5));
                    return "done";
                },
                config);
        assertEquals(ExecutionStatus.SUCCEEDED, out2.status());

        var allSpans = snapshotSpans();
        assertStepExportedOnce(allSpans, stepOp.id(), StatusCode.OK);
        assertEquals(
                mode == OtelPlugin.Mode.EXECUTION ? 1 : 2,
                operationSpans(allSpans, waitOp.id()).size());
        assertEquals(1, spansNamed(allSpans, "Workflow").size());
        assertEquals(2, spansNamed(allSpans, "Invocation").size());
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void mixedSequence_stepAWaitResumeStepBFailRetry_exportsEachStepOnce(OtelPlugin.Mode mode) {
        var config = buildConfig(mode);
        var stepAExecs = new AtomicInteger();
        var stepBExecs = new AtomicInteger();
        var invocations = new AtomicInteger();

        // Inv 1: STEP A + WAIT -> PENDING
        var out1 = execute(
                buildInput(List.of()),
                (input, ctx) -> runMixedWorkflow(ctx, stepAExecs, stepBExecs, invocations, false),
                config);
        assertEquals(ExecutionStatus.PENDING, out1.status());

        var stepA = requireUniqueOperationByName("stepA");
        var wait1 = requireUniqueOperationByName("wait1");
        var afterInv1 = snapshotSpans();
        assertStepExportedOnce(afterInv1, stepA.id(), StatusCode.OK);
        var inv1WaitSpans = operationSpans(afterInv1, wait1.id());
        if (mode == OtelPlugin.Mode.EXECUTION) {
            assertEquals(0, inv1WaitSpans.size(), "Execution view defers WAIT span until completion");
        } else {
            assertEquals(1, inv1WaitSpans.size(), "Invocation view exports initial STARTED WAIT span");
            assertEquals("STARTED", inv1WaitSpans.get(0).getAttributes().get(SpanAttributes.DURABLE_OPERATION_STATUS));
        }

        assertTrue(client.advanceTime());
        var updatedBeforeInv2 = client.getUpdatedOperationIdsSinceLastInvocation();
        assertEquals(List.of(wait1.id()), updatedBeforeInv2);

        // Inv 2: STEP B succeeds, then invocation fails
        assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(updatedBeforeInv2),
                        (input, ctx) -> runMixedWorkflow(ctx, stepAExecs, stepBExecs, invocations, true),
                        config));

        var stepB = requireUniqueOperationByName("stepB");
        var afterInv2 = snapshotSpans();
        var inv2Spans = afterInv2.subList(afterInv1.size(), afterInv2.size());
        assertNoOperationOrAttemptSpans(inv2Spans, stepA.id());
        assertStepExportedOnce(inv2Spans, stepB.id(), StatusCode.OK);
        var inv2WaitSpans = operationSpans(inv2Spans, wait1.id());
        assertEquals(1, inv2WaitSpans.size(), "Resumed invocation must export completed WAIT span");
        assertEquals(StatusCode.OK, inv2WaitSpans.get(0).getStatus().getStatusCode());
        assertEquals("SUCCEEDED", inv2WaitSpans.get(0).getAttributes().get(SpanAttributes.DURABLE_OPERATION_STATUS));

        // Inv 3: retry after Inv 2 failure; updatedOperationIds retains wait1 & stepB, excludes stepA
        var retryInput = buildInput(List.of(wait1.id(), stepB.id()));
        assertFalse(retryInput.updatedOperationIds().contains(stepA.id()));
        assertTrue(retryInput.updatedOperationIds().contains(wait1.id()));
        assertTrue(retryInput.updatedOperationIds().contains(stepB.id()));

        var out3 = execute(
                retryInput, (input, ctx) -> runMixedWorkflow(ctx, stepAExecs, stepBExecs, invocations, false), config);
        assertEquals(ExecutionStatus.SUCCEEDED, out3.status());
        assertEquals("\"A+B\"", out3.result());
        assertEquals(1, stepAExecs.get());
        assertEquals(1, stepBExecs.get());

        var allSpans = snapshotSpans();
        var inv3Spans = allSpans.subList(afterInv2.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(inv3Spans, stepA.id());
        assertNoOperationOrAttemptSpans(inv3Spans, stepB.id());
        assertStepExportedOnce(allSpans, stepA.id(), StatusCode.OK);
        assertStepExportedOnce(allSpans, stepB.id(), StatusCode.OK);
        assertEquals(1, spansNamed(allSpans, "Workflow").size());
        assertEquals(3, spansNamed(allSpans, "Invocation").size());
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void atLeastOnceAsyncStepThenInvocationFailureAndRetry_exportsStepSpanOnce(OtelPlugin.Mode mode) {
        var config = buildConfig(mode);
        var asyncConfig = StepConfig.builder()
                .semanticsPerRetry(StepSemantics.AT_LEAST_ONCE_ASYNC)
                .build();
        var stepExecutions = new AtomicInteger();
        var invocations = new AtomicInteger();

        assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(List.of()),
                        (input, ctx) -> {
                            invocations.incrementAndGet();
                            var val = ctx.step(
                                    "async-step",
                                    String.class,
                                    s -> {
                                        stepExecutions.incrementAndGet();
                                        return "async-ok";
                                    },
                                    asyncConfig);
                            if (invocations.get() == 1) {
                                throw retryableInvocationFailure();
                            }
                            return val;
                        },
                        config));

        var stepOp = requireUniqueOperationByName("async-step");
        assertEquals(OperationStatus.SUCCEEDED, stepOp.status());
        var afterInv1 = snapshotSpans();
        assertStepExportedOnce(afterInv1, stepOp.id(), StatusCode.OK);

        var retryInput = buildInput(List.of(stepOp.id()));
        assertTrue(retryInput.updatedOperationIds().contains(stepOp.id()));

        var out = execute(
                retryInput,
                (input, ctx) -> {
                    invocations.incrementAndGet();
                    return ctx.step(
                            "async-step",
                            String.class,
                            s -> {
                                stepExecutions.incrementAndGet();
                                return "async-ok";
                            },
                            asyncConfig);
                },
                config);
        assertEquals(ExecutionStatus.SUCCEEDED, out.status());
        assertEquals("\"async-ok\"", out.result());
        assertEquals(1, stepExecutions.get());

        var allSpans = snapshotSpans();
        var retrySpans = allSpans.subList(afterInv1.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(retrySpans, stepOp.id());
        assertStepExportedOnce(allSpans, stepOp.id(), StatusCode.OK);
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void waitForConditionThenInvocationFailureAndRetry_exportsStepSpanOnce(OtelPlugin.Mode mode) {
        var config = buildConfig(mode);
        var wfcConfig =
                WaitForConditionConfig.<String>builder().initialState("init").build();
        var checkExecutions = new AtomicInteger();

        assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(List.of()),
                        (input, ctx) -> {
                            ctx.waitForCondition(
                                    "poll-cond",
                                    String.class,
                                    (state, stepCtx) -> {
                                        checkExecutions.incrementAndGet();
                                        return WaitForConditionResult.stopPolling("done");
                                    },
                                    wfcConfig);
                            throw retryableInvocationFailure();
                        },
                        config));

        var op = requireUniqueOperationByName("poll-cond");
        assertEquals(OperationType.STEP, op.type());
        assertEquals("WaitForCondition", op.subType());
        assertEquals(OperationStatus.SUCCEEDED, op.status());
        var afterInv1 = snapshotSpans();
        assertStepExportedOnce(afterInv1, op.id(), StatusCode.OK);

        var retryInput = buildInput(List.of(op.id()));
        assertTrue(retryInput.updatedOperationIds().contains(op.id()));

        var out = execute(
                retryInput,
                (input, ctx) -> ctx.waitForCondition(
                        "poll-cond",
                        String.class,
                        (state, stepCtx) -> {
                            checkExecutions.incrementAndGet();
                            return WaitForConditionResult.stopPolling("done");
                        },
                        wfcConfig),
                config);
        assertEquals(ExecutionStatus.SUCCEEDED, out.status());
        assertEquals("\"done\"", out.result());
        assertEquals(1, checkExecutions.get());

        var allSpans = snapshotSpans();
        var retrySpans = allSpans.subList(afterInv1.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(retrySpans, op.id());
        assertStepExportedOnce(allSpans, op.id(), StatusCode.OK);
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void persistedSucceedCheckpointWithLostResponse_recoversResultWithoutReplaySpan(OtelPlugin.Mode mode) {
        var injections = new AtomicInteger();
        var lostClient = new LostTerminalResponseClient(OperationAction.SUCCEED, injections);
        var config = buildConfig(mode, lostClient);
        var stepExecutions = new AtomicInteger();

        var thrown = assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(List.of(), lostClient),
                        (input, ctx) -> {
                            var val = ctx.step("work", String.class, stepCtx -> {
                                stepExecutions.incrementAndGet();
                                return "ok";
                            });
                            return val + "-done";
                        },
                        config));
        assertTrue(thrown.isRetryable(), "Lost checkpoint response must produce a retryable invocation failure");
        assertInstanceOf(SdkClientException.class, thrown.getCause());
        assertEquals(1, injections.get(), "Simulated response loss must trigger exactly once");
        assertEquals(1, stepExecutions.get());

        var stepOp = requireUniqueOperationByName("work", lostClient);
        assertEquals(OperationStatus.SUCCEEDED, stepOp.status());
        assertEquals("\"ok\"", stepOp.stepDetails().result());

        var afterInv1 = snapshotSpans();
        assertLostResponseFirstInvocationSpans(afterInv1, stepOp.id(), mode, "SUCCEEDED");

        var retryInput = buildInput(List.of(stepOp.id()), lostClient);
        var output = execute(
                retryInput,
                (input, ctx) -> {
                    var val = ctx.step("work", String.class, stepCtx -> {
                        stepExecutions.incrementAndGet();
                        return "ok";
                    });
                    return val + "-done";
                },
                config);

        assertEquals(ExecutionStatus.SUCCEEDED, output.status());
        assertEquals("\"ok-done\"", output.result());
        assertEquals(1, stepExecutions.get(), "Step body must execute once across retry");

        var allSpans = snapshotSpans();
        var retrySpans = allSpans.subList(afterInv1.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(retrySpans, stepOp.id());
        assertEquals(1, attemptSpans(allSpans, stepOp.id()).size());
    }

    @ParameterizedTest
    @EnumSource(OtelPlugin.Mode.class)
    void persistedFailCheckpointWithLostResponse_replaysFailureWithoutReplaySpan(OtelPlugin.Mode mode) {
        var injections = new AtomicInteger();
        var lostClient = new LostTerminalResponseClient(OperationAction.FAIL, injections);
        var config = buildConfig(mode, lostClient);
        var stepExecutions = new AtomicInteger();
        var noRetry = StepConfig.builder()
                .retryStrategy(RetryStrategies.Presets.NO_RETRY)
                .build();

        var thrown = assertThrows(
                UnrecoverableDurableExecutionException.class,
                () -> execute(
                        buildInput(List.of(), lostClient),
                        (input, ctx) -> runStepWithHandledFailure(ctx, stepExecutions, noRetry),
                        config));
        assertTrue(thrown.isRetryable(), "Lost checkpoint response must produce a retryable invocation failure");
        assertInstanceOf(SdkClientException.class, thrown.getCause());
        assertEquals(1, injections.get(), "Simulated response loss must trigger exactly once");
        assertEquals(1, stepExecutions.get());

        var stepOp = requireUniqueOperationByName("failing-step", lostClient);
        assertEquals(OperationStatus.FAILED, stepOp.status());
        assertNotNull(stepOp.stepDetails().error());
        assertEquals("boom", stepOp.stepDetails().error().errorMessage());

        var afterInv1 = snapshotSpans();
        assertLostResponseFirstInvocationSpans(afterInv1, stepOp.id(), mode, "FAILED");

        var retryInput = buildInput(List.of(stepOp.id()), lostClient);
        var output =
                execute(retryInput, (input, ctx) -> runStepWithHandledFailure(ctx, stepExecutions, noRetry), config);

        assertEquals(ExecutionStatus.SUCCEEDED, output.status());
        assertEquals("\"recovered:boom\"", output.result());
        assertEquals(1, stepExecutions.get(), "Failed step body must execute once across retry");

        var allSpans = snapshotSpans();
        var retrySpans = allSpans.subList(afterInv1.size(), allSpans.size());
        assertNoOperationOrAttemptSpans(retrySpans, stepOp.id());
        assertEquals(1, attemptSpans(allSpans, stepOp.id()).size());
    }

    // ─── Handler helpers ──────────────────────────────────────────────────

    private static String runSimpleStepAndFailFirstInvocation(
            DurableContext ctx, AtomicInteger stepExecutions, AtomicInteger invocations) {
        invocations.incrementAndGet();
        var val = ctx.step("work", String.class, stepCtx -> {
            stepExecutions.incrementAndGet();
            return "ok";
        });
        if (invocations.get() == 1) {
            throw retryableInvocationFailure();
        }
        return val + "-done";
    }

    private static String runFailingStepAndFailFirstInvocation(
            DurableContext ctx, AtomicInteger stepExecutions, AtomicInteger invocations, StepConfig noRetry) {
        invocations.incrementAndGet();
        try {
            ctx.step(
                    "failing-step",
                    String.class,
                    stepCtx -> {
                        stepExecutions.incrementAndGet();
                        throw new IllegalStateException("boom");
                    },
                    noRetry);
            if (invocations.get() == 1) {
                throw retryableInvocationFailure();
            }
            return "unexpected";
        } catch (IllegalStateException e) {
            if (invocations.get() == 1) {
                throw retryableInvocationFailure();
            }
            return "recovered:" + e.getMessage();
        }
    }

    private static String runMixedWorkflow(
            DurableContext ctx,
            AtomicInteger stepAExecs,
            AtomicInteger stepBExecs,
            AtomicInteger invocations,
            boolean failAfterStepB) {
        invocations.incrementAndGet();
        var a = ctx.step("stepA", String.class, s -> {
            stepAExecs.incrementAndGet();
            return "A";
        });
        ctx.wait("wait1", Duration.ofSeconds(5));
        var b = ctx.step("stepB", String.class, s -> {
            stepBExecs.incrementAndGet();
            return "B";
        });
        if (failAfterStepB) {
            throw retryableInvocationFailure();
        }
        return a + "+" + b;
    }

    // ─── Execution & assertion helpers ────────────────────────────────────

    private static String runStepWithHandledFailure(
            DurableContext ctx, AtomicInteger stepExecutions, StepConfig noRetry) {
        try {
            ctx.step(
                    "failing-step",
                    String.class,
                    stepCtx -> {
                        stepExecutions.incrementAndGet();
                        throw new IllegalStateException("boom");
                    },
                    noRetry);
            return "unexpected";
        } catch (IllegalStateException e) {
            return "recovered:" + e.getMessage();
        }
    }

    private DurableConfig buildConfig(OtelPlugin.Mode mode) {
        return buildConfig(mode, client);
    }

    private DurableConfig buildConfig(OtelPlugin.Mode mode, LocalMemoryExecutionClient targetClient) {
        var otelFactory = OtelPlugin.factory(
                mode,
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spanExporter)),
                OtelPluginConfig.builder()
                        .contextExtractor(() -> null)
                        .enableMdc(false)
                        .build());
        return DurableConfig.builder()
                .withDurableExecutionClient(targetClient)
                .withPlugins(otelFactory)
                .build();
    }

    private software.amazon.lambda.durable.model.DurableExecutionOutput execute(
            DurableExecutionInput input,
            java.util.function.BiFunction<String, DurableContext, String> handler,
            DurableConfig config) {
        return DurableExecutor.execute(input, null, TypeToken.get(String.class), handler, config);
    }

    private DurableExecutionInput buildInput(List<String> updatedOperationIds) {
        return buildInput(updatedOperationIds, client);
    }

    private DurableExecutionInput buildInput(
            List<String> updatedOperationIds, LocalMemoryExecutionClient targetClient) {
        var ops = new ArrayList<Operation>();
        ops.add(Operation.builder()
                .id(EXEC_OP_ID)
                .type(OperationType.EXECUTION)
                .status(OperationStatus.STARTED)
                .startTimestamp(BASE_TIME)
                .executionDetails(
                        ExecutionDetails.builder().inputPayload("\"input\"").build())
                .build());
        targetClient.getAllOperations().stream()
                .filter(op -> op.type() != OperationType.EXECUTION)
                .forEach(ops::add);
        return new DurableExecutionInput(
                EXEC_ARN,
                "token-" + (++tokenSeq),
                CheckpointUpdatedExecutionState.builder().operations(ops).build(),
                updatedOperationIds);
    }

    private Operation requireUniqueOperationByName(String name) {
        return requireUniqueOperationByName(name, client);
    }

    private Operation requireUniqueOperationByName(String name, LocalMemoryExecutionClient targetClient) {
        var matches = targetClient.getAllOperations().stream()
                .filter(o -> name.equals(o.name()))
                .toList();
        assertEquals(1, matches.size(), "Expected exactly 1 operation named '" + name + "'");
        return matches.get(0);
    }

    private static void assertLostResponseFirstInvocationSpans(
            List<SpanData> spans, String opId, OtelPlugin.Mode mode, String expectedAttemptOutcome) {
        var attempts = attemptSpans(spans, opId);
        assertEquals(1, attempts.size(), "Attempt span must be exported before checkpoint response loss");
        var attempt = attempts.get(0);
        assertEquals(expectedAttemptOutcome, attempt.getAttributes().get(SpanAttributes.DURABLE_ATTEMPT_OUTCOME));

        var invSpans = spansNamed(spans, "Invocation");
        assertEquals(1, invSpans.size());
        assertEquals("RETRYING", invSpans.get(0).getAttributes().get(SpanAttributes.DURABLE_INVOCATION_STATUS));

        var opSpans = operationSpans(spans, opId);
        if (mode == OtelPlugin.Mode.EXECUTION) {
            assertEquals(0, opSpans.size(), "Execution view has no exported operation span when response is lost");
            assertTrue(SpanId.isValid(attempt.getParentSpanId()));
            assertTrue(
                    spans.stream().noneMatch(s -> s.getSpanId().equals(attempt.getParentSpanId())),
                    "Execution-view attempt references an operation span ID not exported");
        } else {
            assertEquals(1, opSpans.size(), "Invocation view closes open operation span at shutdown");
            assertEquals("STARTED", opSpans.get(0).getAttributes().get(SpanAttributes.DURABLE_OPERATION_STATUS));
        }
    }

    private static final class LostTerminalResponseClient extends LocalMemoryExecutionClient {
        private final OperationAction targetAction;
        private final AtomicInteger injectionCount;

        LostTerminalResponseClient(OperationAction targetAction, AtomicInteger injectionCount) {
            this.targetAction = targetAction;
            this.injectionCount = injectionCount;
        }

        @Override
        public CheckpointDurableExecutionResponse checkpoint(String arn, String token, List<OperationUpdate> updates) {
            var response = super.checkpoint(arn, token, updates);
            boolean hasTarget =
                    updates.stream().anyMatch(u -> u.type() == OperationType.STEP && u.action() == targetAction);
            if (hasTarget && injectionCount.compareAndSet(0, 1)) {
                throw SdkClientException.create("Simulated lost checkpoint response");
            }
            return response;
        }
    }

    private List<SpanData> snapshotSpans() {
        return List.copyOf(spanExporter.getFinishedSpanItems());
    }

    private static void assertStepExportedOnce(List<SpanData> spans, String opId, StatusCode expectedStatus) {
        var opSpans = operationSpans(spans, opId);
        var attemptSpans = attemptSpans(spans, opId);
        assertEquals(1, opSpans.size(), "Expected 1 STEP operation span for " + opId);
        assertEquals(expectedStatus, opSpans.get(0).getStatus().getStatusCode());
        assertEquals(1, attemptSpans.size(), "Expected 1 STEP attempt span for " + opId);
        assertEquals(2, allSpansForOperation(spans, opId).size(), "No unexpected spans should exist for STEP " + opId);
    }

    private static void assertNoOperationOrAttemptSpans(List<SpanData> spans, String opId) {
        assertEquals(
                0,
                allSpansForOperation(spans, opId).size(),
                "Expected no additional operation or attempt spans for " + opId);
    }

    private static List<SpanData> allSpansForOperation(List<SpanData> spans, String opId) {
        return spans.stream()
                .filter(s -> opId.equals(s.getAttributes().get(SpanAttributes.DURABLE_OPERATION_ID)))
                .toList();
    }

    private static List<SpanData> operationSpans(List<SpanData> spans, String opId) {
        return allSpansForOperation(spans, opId).stream()
                .filter(s -> s.getAttributes().get(SpanAttributes.DURABLE_OPERATION_STATUS) != null
                        && s.getAttributes().get(SpanAttributes.DURABLE_ATTEMPT_OUTCOME) == null)
                .toList();
    }

    private static List<SpanData> attemptSpans(List<SpanData> spans, String opId) {
        return allSpansForOperation(spans, opId).stream()
                .filter(s -> s.getAttributes().get(SpanAttributes.DURABLE_ATTEMPT_OUTCOME) != null)
                .toList();
    }

    private static List<SpanData> spansNamed(List<SpanData> spans, String name) {
        return spans.stream().filter(s -> name.equals(s.getName())).toList();
    }

    private static UnrecoverableDurableExecutionException retryableInvocationFailure() {
        return new UnrecoverableDurableExecutionException(
                ErrorObject.builder()
                        .errorType("TransientInvocationFailure")
                        .errorMessage("Simulated retryable invocation failure")
                        .build(),
                true);
    }
}
