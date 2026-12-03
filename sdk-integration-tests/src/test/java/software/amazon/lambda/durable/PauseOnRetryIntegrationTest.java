// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.retry.JitterStrategy;
import software.amazon.lambda.durable.retry.RetryDecision;
import software.amazon.lambda.durable.retry.RetryStrategies;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

class PauseOnRetryIntegrationTest {

    @Test
    void retryDecisionPausesTheExecutionAndResumeContinuesTheStep() {
        var attempts = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> context.step(
                        "flaky",
                        String.class,
                        stepContext -> {
                            if (attempts.incrementAndGet() <= 2) {
                                throw new IllegalStateException("boom");
                            }
                            return "done";
                        },
                        StepConfig.builder()
                                .retryStrategy((error, attempt) -> attempt <= 2
                                        ? RetryDecision.retry(Duration.ofSeconds(1), attempt == 2)
                                        : RetryDecision.fail())
                                .build()));

        var paused = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.PENDING, paused.getStatus());
        assertEquals(2, attempts.get());
        assertEquals(OperationStatus.PENDING, runner.getOperation("flaky").getStatus());
        assertEquals(2, runner.getOperation("flaky").getAttempt());

        runner.resumeExecution();
        var resumed = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.SUCCEEDED, resumed.getStatus());
        assertEquals("done", resumed.getResult(String.class));
        assertEquals(3, attempts.get());
    }

    @Test
    void pauseEveryPausesOnTheConfiguredAttempt() {
        var attempts = new AtomicInteger();
        var retry = RetryStrategies.exponentialBackoff(
                5, Duration.ofSeconds(1), Duration.ofSeconds(5), 2.0, JitterStrategy.NONE, 2);
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> context.step(
                        "flaky",
                        String.class,
                        stepContext -> {
                            if (attempts.incrementAndGet() <= 3) {
                                throw new IllegalStateException("boom");
                            }
                            return "done";
                        },
                        StepConfig.builder().retryStrategy(retry).build()));

        var paused = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.PENDING, paused.getStatus());
        assertEquals(2, attempts.get());

        runner.resumeExecution();
        var resumed = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.SUCCEEDED, resumed.getStatus());
        assertEquals("done", resumed.getResult(String.class));
        assertEquals(4, attempts.get());
    }

    @Test
    void pauseInOneParallelBranchStopsTheSiblingAndTheSiblingRunsAgainAfterResume() throws Exception {
        var siblingStarted = new CountDownLatch(1);
        var siblingRuns = new AtomicInteger();
        var pausingRuns = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            var parallel = context.parallel("branches");
            try (parallel) {
                parallel.branch(
                        "pausing",
                        String.class,
                        branch -> branch.step(
                                "flaky",
                                String.class,
                                stepContext -> {
                                    awaitLatch(siblingStarted);
                                    if (pausingRuns.incrementAndGet() == 1) {
                                        throw new IllegalStateException("boom");
                                    }
                                    return "pausing-done";
                                },
                                StepConfig.builder()
                                        .retryStrategy(
                                                (error, attempt) -> RetryDecision.retry(Duration.ofSeconds(1), true))
                                        .build()));
                parallel.branch(
                        "sibling",
                        String.class,
                        branch -> branch.step("slow", String.class, stepContext -> {
                            siblingRuns.incrementAndGet();
                            siblingStarted.countDown();
                            sleep(1000);
                            return "sibling-done";
                        }));
            }
            return String.valueOf(parallel.get().succeeded());
        });

        var paused = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.PENDING, paused.getStatus());
        assertEquals(1, siblingRuns.get());

        runner.resumeExecution();
        var resumed = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.SUCCEEDED, resumed.getStatus());
        assertEquals("2", resumed.getResult(String.class));
        assertEquals(2, siblingRuns.get());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
