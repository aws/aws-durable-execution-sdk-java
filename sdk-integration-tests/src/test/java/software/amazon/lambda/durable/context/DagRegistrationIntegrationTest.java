// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.lambda.durable.exception.DagCycleException;
import software.amazon.lambda.durable.exception.DagDuplicateTaskException;
import software.amazon.lambda.durable.exception.DagForeignDependencyException;
import software.amazon.lambda.durable.exception.DagInvalidTaskNameException;
import software.amazon.lambda.durable.exception.DagRegistrationClosedException;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

/** DAG registration through the local runner. The first run fails live. The second run replays the failure. */
class DagRegistrationIntegrationTest {

    private static Stream<Class<?>> registrationErrors() {
        return Stream.of(
                DagInvalidTaskNameException.class,
                DagDuplicateTaskException.class,
                DagForeignDependencyException.class,
                DagCycleException.class,
                DagRegistrationClosedException.class);
    }

    private static void register(Class<?> error, DagContext d, DagContext closed) {
        var a = d.step("a", String.class, (deps, ctx) -> "v");
        if (error == DagInvalidTaskNameException.class) {
            d.step("bad name", String.class, (deps, ctx) -> "v");
        } else if (error == DagDuplicateTaskException.class) {
            d.step("a", String.class, (deps, ctx) -> "v");
        } else if (error == DagForeignDependencyException.class) {
            a.reads(OTHER.get());
        } else if (error == DagCycleException.class) {
            a.reads(a);
        } else {
            closed.step("late", String.class, (deps, ctx) -> "v");
        }
    }

    private static final AtomicReference<TaskHandle<String>> OTHER = new AtomicReference<>();

    @ParameterizedTest
    @MethodSource("registrationErrors")
    void registrationErrorFailsTheDagLiveAndOnReplay(Class<?> error) {
        var registrations = new AtomicInteger();
        var closedDag = new AtomicReference<DagContext>();
        // A first DAG supplies a closed context and a handle that belongs to another DAG.
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            var impl = (DurableContextImpl) ctx;
            try {
                impl.dag("first", d -> {
                    closedDag.set(d);
                    OTHER.set(d.step("other", String.class, (deps, c) -> "v"));
                });
            } catch (UnsupportedOperationException expected) {
                // a valid DAG fails as not implemented
            }
            impl.dag("second", d -> {
                registrations.incrementAndGet();
                register(error, d, closedDag.get());
            });
            return "unreachable";
        });

        var live = runner.run("x");
        assertEquals(ExecutionStatus.FAILED, live.getStatus());
        assertEquals(error.getName(), live.getError().orElseThrow().errorType());
        assertEquals(1, registrations.get());

        var replay = runner.run("x");
        assertEquals(ExecutionStatus.FAILED, replay.getStatus());
        assertEquals(error.getName(), replay.getError().orElseThrow().errorType());
        // A late registration fails the execution before the DAG checkpoints its own failure. So the replay runs
        // register again and fails the same way. Every other error is checkpointed with the DAG and replays from it.
        var expectedRegistrations = error == DagRegistrationClosedException.class ? 2 : 1;
        assertEquals(
                expectedRegistrations,
                registrations.get(),
                "a checkpointed DAG failure replays without running register");
    }

    @Test
    void caughtRegistrationErrorFailsTheDagLiveAndOnReplay() {
        var registrations = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ((DurableContextImpl) ctx).dag("caught", d -> {
                registrations.incrementAndGet();
                d.step("a", String.class, (deps, c) -> "v");
                try {
                    d.step("a", String.class, (deps, c) -> "w");
                } catch (DagDuplicateTaskException expected) {
                    // The DAG must still fail after the callback returns.
                }
            });
            return "unreachable";
        });

        for (var run = 0; run < 2; run++) {
            var result = runner.run("x");
            assertEquals(ExecutionStatus.FAILED, result.getStatus());
            assertEquals(
                    DagDuplicateTaskException.class.getName(),
                    result.getError().orElseThrow().errorType());
        }
        assertEquals(1, registrations.get(), "a failed DAG replays without running register");
    }

    @Test
    void caughtRegistrationErrorWinsOverLaterCycleLiveAndOnReplay() {
        var registrations = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ((DurableContextImpl) ctx).dag("caught-then-cycle", d -> {
                registrations.incrementAndGet();
                var a = d.step("a", String.class, (deps, c) -> "v");
                try {
                    d.step("a", String.class, (deps, c) -> "w");
                } catch (DagDuplicateTaskException expected) {
                    // The recorded error must be raised before cycle validation.
                }
                a.reads(a);
            });
            return "unreachable";
        });

        for (var run = 0; run < 2; run++) {
            var result = runner.run("x");
            assertEquals(ExecutionStatus.FAILED, result.getStatus());
            assertEquals(
                    DagDuplicateTaskException.class.getName(),
                    result.getError().orElseThrow().errorType());
        }
        assertEquals(1, registrations.get(), "a failed DAG replays without running register");
    }

    @Test
    void stepRejectsNullFunctionDuringRegistration() {
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ((DurableContextImpl) ctx).dag("dag", d -> d.step("a", String.class, null));
            return "unreachable";
        });

        var result = runner.run("x");

        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(
                NullPointerException.class.getName(),
                result.getError().orElseThrow().errorType());
    }

    @Test
    void triggerRuleRejectsNullDuringRegistration() {
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ((DurableContextImpl) ctx).dag("dag", d -> {
                var task = d.step("a", String.class, (deps, c) -> "v");
                task.triggerRule(null);
            });
            return "unreachable";
        });

        var result = runner.run("x");

        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(
                NullPointerException.class.getName(),
                result.getError().orElseThrow().errorType());
    }

    @Test
    void runIfRejectsNullDuringRegistration() {
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ((DurableContextImpl) ctx).dag("dag", d -> {
                var task = d.step("a", String.class, (deps, c) -> "v");
                task.runIf(null);
            });
            return "unreachable";
        });

        var result = runner.run("x");

        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(
                NullPointerException.class.getName(),
                result.getError().orElseThrow().errorType());
    }

    @Test
    void caughtLateRegistrationStillFailsTheExecutionLiveAndOnReplay() {
        var stored = new AtomicReference<DagContext>();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            try {
                ((DurableContextImpl) ctx).dag("first", d -> {
                    d.step("a", String.class, (deps, c) -> "v");
                    stored.set(d);
                });
            } catch (UnsupportedOperationException expected) {
                // registration passed. The DAG then fails as not implemented
            }
            try {
                stored.get().step("late", String.class, (deps, c) -> "v");
            } catch (DagRegistrationClosedException expected) {
                // The execution must still fail after the caller catches the error.
            }
            ctx.wait("pause", Duration.ofSeconds(1));
            return "done";
        });

        for (var run = 0; run < 2; run++) {
            var result = runner.run("x");
            assertEquals(ExecutionStatus.FAILED, result.getStatus());
            assertEquals(
                    DagRegistrationClosedException.class.getName(),
                    result.getError().orElseThrow().errorType());
        }
    }

    @Test
    void validRegistrationFailsAsNotImplemented() {
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            ((DurableContextImpl) ctx).dag("ok", d -> {
                var a = d.step("a", Integer.class, (deps, c) -> 1);
                d.step("b", Integer.class, (deps, c) -> deps.get(a).orElse(0) + 1)
                        .reads(a)
                        .after(a);
            });
            return "unreachable";
        });
        var result = runner.run("x");
        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertEquals(
                UnsupportedOperationException.class.getName(),
                result.getError().orElseThrow().errorType());
    }

    @Test
    void taskMethodFromStoredReferenceAfterRegistrationFailsLiveAndOnReplay() {
        var stored = new AtomicReference<DagContext>();
        var runner = LocalDurableTestRunner.create(String.class, (input, ctx) -> {
            try {
                ((DurableContextImpl) ctx).dag("first", d -> {
                    d.step("a", String.class, (deps, c) -> "v");
                    stored.set(d);
                });
            } catch (UnsupportedOperationException expected) {
                // registration passed. The DAG then fails as not implemented
            }
            stored.get().step("late", List.class, (deps, c) -> List.of());
            return "unreachable";
        });
        for (var run = 0; run < 2; run++) {
            var result = runner.run("x");
            assertEquals(ExecutionStatus.FAILED, result.getStatus());
            assertEquals(
                    DagRegistrationClosedException.class.getName(),
                    result.getError().orElseThrow().errorType());
        }
    }
}
