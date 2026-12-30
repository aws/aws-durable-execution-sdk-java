// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import software.amazon.lambda.durable.config.MapConfig;
import software.amazon.lambda.durable.config.NestingType;
import software.amazon.lambda.durable.config.ParallelConfig;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.context.BaseContext;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.retry.RetryDecision;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

/** The context must leave replay mode once the first operation that completed during suspension is consumed. */
class ReplayModeAfterSuspensionTest {

    @Test
    void waitCompletedDuringSuspension_codeAfterWaitIsNotReplay() {
        var replayStates = new ArrayList<Boolean>();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ctx.step("before", String.class, s -> "a");
            ctx.wait("pause", Duration.ofSeconds(1));
            replayStates.add(ctx.isReplaying());
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        replayStates.clear();
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of(false), replayStates);
    }

    @Test
    void callbackCompletedDuringSuspension_codeAfterGetIsNotReplay() {
        var replayStates = new ArrayList<Boolean>();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var cb = ctx.createCallback("approval", String.class);
            var value = cb.get();
            replayStates.add(ctx.isReplaying());
            return value;
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        replayStates.clear();
        runner.completeCallback(runner.getCallbackId("approval"), "\"ok\"");
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of(false), replayStates);
    }

    @Test
    void waitAsyncThenStep_intermediateStepStaysReplay() {
        var states = new ArrayList<String>();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var w = ctx.waitAsync("pause", Duration.ofSeconds(1));
            ctx.step("middle", String.class, s -> "m");
            states.add("middle=" + ctx.isReplaying());
            w.get();
            states.add("after=" + ctx.isReplaying());
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        states.clear();
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("middle=true", "after=false"), states);
    }

    @Test
    void waitFinishedInOlderInvocation_staysReplay() {
        var states = new ArrayList<String>();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ctx.wait("w1", Duration.ofSeconds(1));
            states.add("afterW1=" + ctx.isReplaying());
            ctx.wait("w2", Duration.ofSeconds(1));
            states.add("afterW2=" + ctx.isReplaying());
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        states.clear();
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("afterW1=true", "afterW2=false"), states);
    }

    @Test
    void logsAfterWait_reachTheLogger_andReplayedLogsDoNot() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var logger = ctx.getLogger(delegate);
            logger.info("before wait");
            ctx.wait("pause", Duration.ofSeconds(1));
            logger.info("after wait");
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        assertEquals(List.of("before wait"), messages);
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("before wait", "after wait"), messages);
    }

    @Test
    void childContextWaitCompletedDuringSuspension_childLogsReachTheLogger() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, ctx) -> ctx.runInChildContext("child", String.class, child -> {
                    var logger = child.getLogger(delegate);
                    logger.info("child before wait");
                    child.wait("pause", Duration.ofSeconds(1));
                    logger.info("child after wait");
                    return "done";
                }));

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("child before wait", "child after wait"), messages);
    }

    @Test
    void parallelBranchWaitCompletedDuringSuspension_branchLogsReachTheLogger() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var futures = new ArrayList<DurableFuture<String>>();
            var parallel = ctx.parallel("par");
            try (parallel) {
                futures.add(parallel.branch("branch-a", String.class, branch -> {
                    var logger = branch.getLogger(delegate);
                    logger.info("branch before wait");
                    branch.wait("pause", Duration.ofSeconds(1));
                    logger.info("branch after wait");
                    return "A";
                }));
            }
            parallel.get();
            return futures.get(0).get();
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("branch before wait", "branch after wait"), messages);
    }

    @Test
    void parallelCompletedDuringInvocation_parentLogsReachTheLogger() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var parallel = ctx.parallel("par");
            try (parallel) {
                parallel.branch("a", String.class, branch -> {
                    branch.wait("pause", Duration.ofSeconds(1));
                    return "A";
                });
            }
            parallel.get();
            ctx.getLogger(delegate).info("after parallel");
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        assertEquals(List.of(), messages);
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("after parallel"), messages);
    }

    @Test
    void mapCompletedDuringInvocation_parentLogsReachTheLogger() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ctx.map("items", List.of("a"), String.class, (item, index, itemCtx) -> {
                itemCtx.wait("pause", Duration.ofSeconds(1));
                return item;
            });
            ctx.getLogger(delegate).info("after map");
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        assertEquals(List.of(), messages);
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("after map"), messages);
    }

    @Test
    void childAwaitingParentCallback_resumesChildAndParentLogging() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var callback = ctx.createCallback("approval", String.class);
            var result = ctx.runInChildContext("child", String.class, child -> {
                child.step("before", String.class, s -> "done");
                var logger = child.getLogger(delegate);
                logger.info("child before callback");
                var value = callback.get();
                logger.info("child after callback");
                return value;
            });
            ctx.getLogger(delegate).info("parent after child");
            return result;
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        assertEquals(List.of("child before callback"), messages);
        runner.completeCallback(runner.getCallbackId("approval"), "\"ok\"");
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("child before callback", "child after callback", "parent after child"), messages);
    }

    @Test
    void virtualRetryContextResultFromOlderInvocation_staysReplay() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var logger = ctx.getLogger(delegate);
            var value = ctx.withRetry("retry", (attempt, c) -> c.step("work", String.class, s -> "v"));
            logger.info("after retry");
            ctx.wait("pause", Duration.ofSeconds(1));
            logger.info("after wait");
            return value;
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("after retry", "after wait"), messages);
    }

    @Test
    void virtualRetryContextWithoutOperations_staysReplay() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var logger = ctx.getLogger(delegate);
            var value = ctx.withRetry("retry", (attempt, c) -> "ok");
            logger.info("after retry");
            ctx.wait("pause", Duration.ofSeconds(1));
            logger.info("after wait");
            return value;
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("after retry", "after wait"), messages);
    }

    @Test
    void completedFlatBranchWithoutOperations_readerStaysReplay() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var logger = ctx.getLogger(delegate);
            var parallel = ctx.parallel(
                    "par",
                    ParallelConfig.builder().nestingType(NestingType.FLAT).build());
            DurableFuture<String> branch;
            try (parallel) {
                branch = parallel.branch("a", String.class, c -> "A");
            }
            parallel.get();
            var value = branch.get();
            logger.info("after branch");
            ctx.wait("pause", Duration.ofSeconds(1));
            logger.info("after wait");
            return value;
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("after branch", "after wait"), messages);
    }

    /** Every pool thread starts with the context of the finished retry block, as a reused thread can. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void coordinatorOnReusedThread_doesNotTakeUnrelatedContextOutOfReplay(boolean useMap) {
        var retryContext = new AtomicReference<DurableContext>();
        var pool = new ThreadPoolExecutor(0, 16, 1, TimeUnit.SECONDS, new SynchronousQueue<>()) {
            @Override
            protected void beforeExecute(Thread thread, Runnable task) {
                BaseContext.CONTEXT.set((BaseContext) retryContext.get());
            }
        };
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, ctx) -> {
                    var value = ctx.withRetry("retry", (attempt, c) -> {
                        retryContext.set(c);
                        return c.step("work", String.class, s -> "v");
                    });
                    if (useMap) {
                        ctx.map("items", List.of("a"), String.class, (item, index, itemCtx) -> {
                            itemCtx.wait("pause", Duration.ofSeconds(1));
                            return item;
                        });
                    } else {
                        var parallel = ctx.parallel("items");
                        try (parallel) {
                            parallel.branch("a", String.class, branchCtx -> {
                                branchCtx.wait("pause", Duration.ofSeconds(1));
                                return "a";
                            });
                        }
                    }
                    return value;
                },
                DurableConfig.builder().withExecutorService(pool).build());

        try {
            assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
            runner.advanceTime();
            assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
            assertTrue(retryContext.get().isReplaying());
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"AT_LEAST_ONCE", "AT_LEAST_ONCE_ASYNC"})
    void stepRetriedAfterDelay_codeAfterStepIsNotReplay(StepSemantics semantics) {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var attempts = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var logger = ctx.getLogger(delegate);
            logger.info("before step");
            var value = ctx.step(
                    "flaky",
                    String.class,
                    s -> {
                        if (attempts.incrementAndGet() == 1) {
                            throw new IllegalStateException("first attempt fails");
                        }
                        return "ok";
                    },
                    StepConfig.builder()
                            .semanticsPerRetry(semantics)
                            .retryStrategy((error, attempt) -> RetryDecision.retry(Duration.ofSeconds(1)))
                            .build());
            logger.info("after step");
            return value;
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("before step", "after step"), messages);
    }

    @Test
    void flatMapBranchStartedAfterSuspension_logsReachTheLogger() {
        var messages = new ArrayList<String>();
        var delegate = recordingLogger(messages);
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ctx.map(
                    "branches",
                    List.of("A", "B"),
                    String.class,
                    (item, index, c) -> {
                        var logger = c.getLogger(delegate);
                        logger.info("start " + item);
                        if (index == 0) {
                            c.wait("pause", Duration.ofSeconds(1));
                            logger.info("resumed " + item);
                        }
                        return item;
                    },
                    MapConfig.builder()
                            .nestingType(NestingType.FLAT)
                            .maxConcurrency(1)
                            .build());
            return "done";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("x").getStatus());
        runner.advanceTime();
        assertEquals(ExecutionStatus.SUCCEEDED, runner.run("x").getStatus());
        assertEquals(List.of("start A", "resumed A", "start B"), messages);
    }

    private static Logger recordingLogger(List<String> messages) {
        return (Logger) Proxy.newProxyInstance(
                Logger.class.getClassLoader(), new Class<?>[] {Logger.class}, (proxy, method, args) -> {
                    var name = method.getName();
                    if (name.equals("info") && args != null && args.length > 0) {
                        messages.add((String) args[0]);
                        return null;
                    }
                    if (name.startsWith("is") && name.endsWith("Enabled")) {
                        return true;
                    }
                    if (name.equals("getName")) {
                        return "recording";
                    }
                    if (name.equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (name.equals("equals")) {
                        return proxy == args[0];
                    }
                    return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
                });
    }
}
