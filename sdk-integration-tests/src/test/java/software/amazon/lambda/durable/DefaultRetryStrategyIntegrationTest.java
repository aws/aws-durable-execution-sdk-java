// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.retry.RetryDecision;
import software.amazon.lambda.durable.retry.RetryStrategies;
import software.amazon.lambda.durable.retry.RetryStrategy;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

class DefaultRetryStrategyIntegrationTest {

    /** Retries the first failed attempt only. */
    private static final RetryStrategy RETRY_ONCE =
            (error, attempt) -> attempt < 2 ? RetryDecision.retry(Duration.ofSeconds(1)) : RetryDecision.fail();

    @Test
    void defaultRetryStrategyAppliesToRootStep() {
        var attempts = new AtomicInteger();
        var runner = runnerWithDefault(
                RETRY_ONCE,
                (context, ignored) -> context.step("always-fails", String.class, stepCtx -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("boom");
                }));

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(2, attempts.get());
        assertEquals(2, runner.getOperation("always-fails").getAttempt());
    }

    @Test
    void stepRetryStrategyWinsOverDefaultRetryStrategy() {
        var attempts = new AtomicInteger();
        var config = DurableConfig.builder()
                .withDefaultRetryStrategy(RetryStrategies.Presets.NO_RETRY)
                .build();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> context.step(
                        "flaky",
                        String.class,
                        stepCtx -> {
                            if (attempts.incrementAndGet() < 3) {
                                throw new IllegalStateException("boom");
                            }
                            return "ok";
                        },
                        StepConfig.builder()
                                .retryStrategy((error, attempt) ->
                                        attempt < 3 ? RetryDecision.retry(Duration.ofSeconds(1)) : RetryDecision.fail())
                                .build()),
                config);

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals("ok", result.getResult(String.class));
        assertEquals(3, attempts.get());
    }

    @Test
    void unconfiguredDefaultKeepsSdkRetryBehavior() {
        var attempts = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> context.step("flaky", String.class, stepCtx -> {
                    if (attempts.incrementAndGet() < 2) {
                        throw new IllegalStateException("boom");
                    }
                    return "ok";
                }));

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals("ok", result.getResult(String.class));
        assertEquals(2, attempts.get());
    }

    @Test
    void defaultRetryStrategyAppliesInChildContext() {
        var attempts = new AtomicInteger();
        var runner = runnerWithDefault(
                RETRY_ONCE,
                (context, ignored) -> context.runInChildContext(
                        "child",
                        String.class,
                        child -> child.step("child-step", String.class, stepCtx -> {
                            attempts.incrementAndGet();
                            throw new IllegalStateException("boom");
                        })));

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(2, attempts.get());
        assertEquals(2, runner.getOperation("child-step").getAttempt());
    }

    @Test
    void defaultRetryStrategyAppliesInMapItem() {
        var attempts = new AtomicInteger();
        var runner = runnerWithDefault(RETRY_ONCE, (context, ignored) -> {
            var result = context.map(
                    "map",
                    List.of("item"),
                    String.class,
                    (item, index, child) -> child.step("item-step", String.class, stepCtx -> {
                        attempts.incrementAndGet();
                        throw new IllegalStateException("boom");
                    }));
            assertNotNull(result.getError(0));
            return "done";
        });

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals(2, attempts.get());
        assertEquals(2, runner.getOperation("item-step").getAttempt());
    }

    @Test
    void defaultRetryStrategyAppliesInParallelBranch() {
        var attempts = new AtomicInteger();
        var runner = runnerWithDefault(RETRY_ONCE, (context, ignored) -> {
            var parallel = context.parallel("parallel");
            try (parallel) {
                parallel.branch(
                        "branch",
                        String.class,
                        child -> child.step("branch-step", String.class, stepCtx -> {
                            attempts.incrementAndGet();
                            throw new IllegalStateException("boom");
                        }));
            }
            var parallelResult = parallel.get();
            assertEquals(1, parallelResult.failed());
            return "done";
        });

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals(2, attempts.get());
        assertEquals(2, runner.getOperation("branch-step").getAttempt());
    }

    @Test
    void defaultRetryStrategyAppliesToWaitForCallbackSubmitterStep() {
        var attempts = new AtomicInteger();
        var runner = runnerWithDefault(
                RETRY_ONCE,
                (context, ignored) -> context.waitForCallback("approval", String.class, (callbackId, stepCtx) -> {
                    if (attempts.incrementAndGet() < 2) {
                        throw new IllegalStateException("submitter failed");
                    }
                }));

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.PENDING, result.getStatus());
        assertEquals(2, attempts.get());
        assertEquals(2, runner.getOperation("approval-submitter").getAttempt());

        runner.completeCallback(runner.getCallbackId("approval-callback"), "\"approved\"");
        result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        assertEquals("approved", result.getResult(String.class));
    }

    @Test
    void noRetryDefaultFailsWaitForCallbackSubmitterWithoutRetry() {
        var attempts = new AtomicInteger();
        var runner = runnerWithDefault(
                RetryStrategies.Presets.NO_RETRY,
                (context, ignored) -> context.waitForCallback("approval", String.class, (callbackId, stepCtx) -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("submitter failed");
                }));

        var result = runner.runUntilComplete("test");

        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(1, attempts.get());
    }

    @Test
    void interruptedAtMostOnceStepUsesDefaultRetryStrategy() {
        var attempts = new AtomicInteger();
        var config =
                DurableConfig.builder().withDefaultRetryStrategy(RETRY_ONCE).build();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> context.step(
                        "step",
                        String.class,
                        stepCtx -> {
                            attempts.incrementAndGet();
                            return "result";
                        },
                        StepConfig.builder()
                                .semanticsPerRetry(StepSemantics.AT_MOST_ONCE)
                                .build()),
                config);

        runner.run("test");
        assertEquals(1, attempts.get());
        runner.resetCheckpointToStarted("step");

        var result = runner.runUntilComplete("test");

        // The interrupted first attempt is attempt 2 on replay. RETRY_ONCE only retries attempt 1.
        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(1, attempts.get());
        assertEquals(2, runner.getOperation("step").getAttempt());
    }

    private static LocalDurableTestRunner<String, String> runnerWithDefault(
            RetryStrategy defaultRetryStrategy, BiFunction<DurableContext, String, String> body) {
        var config = DurableConfig.builder()
                .withDefaultRetryStrategy(defaultRetryStrategy)
                .build();
        return LocalDurableTestRunner.create(String.class, (input, context) -> body.apply(context, input), config);
    }
}
