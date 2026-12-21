// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static software.amazon.lambda.durable.model.ExecutionStatus.FAILED;
import static software.amazon.lambda.durable.model.ExecutionStatus.PENDING;
import static software.amazon.lambda.durable.model.ExecutionStatus.SUCCEEDED;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.lambda.durable.config.CallbackConfig;
import software.amazon.lambda.durable.config.RunInChildContextConfig;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.WaitForCallbackConfig;
import software.amazon.lambda.durable.exception.ChildContextFailedException;
import software.amazon.lambda.durable.exception.NonDeterministicExecutionException;
import software.amazon.lambda.durable.plugin.DurableExecutionPlugin;
import software.amazon.lambda.durable.plugin.OperationEndInfo;
import software.amazon.lambda.durable.plugin.OperationInfo;
import software.amazon.lambda.durable.plugin.UserFunctionEndInfo;
import software.amazon.lambda.durable.plugin.UserFunctionStartInfo;
import software.amazon.lambda.durable.serde.JacksonSerDes;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

/** Integration tests for caller-chosen operation subtypes. */
class CustomSubTypeIntegrationTest {

    @Test
    void customSubTypesAreRecordedAndSurviveReplay() {
        var stepExecutions = new AtomicInteger();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            var callback = context.createCallback("approval", String.class, callbackConfig("Approval"));
            var order = context.runInChildContext(
                    "order",
                    String.class,
                    child -> child.step(
                            "reserve",
                            String.class,
                            stepContext -> "reserved-" + stepExecutions.incrementAndGet(),
                            stepConfig("ReserveStock")),
                    childConfig("Order"));
            return order + "-" + callback.get();
        });

        assertEquals(PENDING, runner.run("input").getStatus());
        runner.completeCallback(runner.getCallbackId("approval"), "\"approved\"");
        var result = runner.run("input");

        assertEquals(SUCCEEDED, result.getStatus());
        assertEquals("reserved-1-approved", result.getResult(String.class));
        assertEquals("Approval", result.getOperation("approval").getSubtype());
        assertEquals("Order", result.getOperation("order").getSubtype());
        assertEquals("ReserveStock", result.getOperation("reserve").getSubtype());
    }

    @Test
    void customSubTypesAreKeptWhenTheConfigSetsItsOwnSerDes() {
        var serDes = new JacksonSerDes();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> context.runInChildContext(
                        "order",
                        String.class,
                        child -> child.step(
                                "reserve",
                                String.class,
                                stepContext -> "done",
                                StepConfig.builder()
                                        .subType("ReserveStock")
                                        .serDes(serDes)
                                        .build()),
                        RunInChildContextConfig.builder()
                                .subType("Order")
                                .serDes(serDes)
                                .build()));

        var result = runner.runUntilComplete("input");

        assertEquals("Order", result.getOperation("order").getSubtype());
        assertEquals("ReserveStock", result.getOperation("reserve").getSubtype());
    }

    @Test
    void unsetAndEmptySubTypesRecordTheDefault() {
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            context.step("unset-step", String.class, stepContext -> "done");
            context.step("empty-step", String.class, stepContext -> "done", stepConfig(""));
            context.runInChildContext("unset-child", String.class, child -> "done");
            context.runInChildContext("empty-child", String.class, child -> "done", childConfig(""));
            context.createCallback("unset-callback", String.class);
            context.createCallback("empty-callback", String.class, callbackConfig(""));
            return "done";
        });

        var result = runner.runUntilComplete("input");

        assertEquals("Step", result.getOperation("unset-step").getSubtype());
        assertEquals("Step", result.getOperation("empty-step").getSubtype());
        assertEquals("RunInChildContext", result.getOperation("unset-child").getSubtype());
        assertEquals("RunInChildContext", result.getOperation("empty-child").getSubtype());
        assertEquals("Callback", result.getOperation("unset-callback").getSubtype());
        assertEquals("Callback", result.getOperation("empty-callback").getSubtype());
    }

    @Test
    void waitForCallbackAppliesSubTypesToItsPartsAndKeepsItsOwn() {
        var config = WaitForCallbackConfig.builder()
                .callbackConfig(callbackConfig("Approval"))
                .stepConfig(stepConfig("RequestApproval"))
                .build();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) ->
                        context.waitForCallback("approve", String.class, (callbackId, stepContext) -> {}, config));

        assertEquals(PENDING, runner.run("input").getStatus());

        assertEquals("WaitForCallback", runner.getOperation("approve").getSubtype());
        assertEquals("Approval", runner.getOperation("approve-callback").getSubtype());
        assertEquals("RequestApproval", runner.getOperation("approve-submitter").getSubtype());
    }

    @Test
    void pluginsReceiveCustomSubTypes() {
        var seen = ConcurrentHashMap.<String>newKeySet();
        var plugin = new DurableExecutionPlugin() {
            @Override
            public void onOperationStart(OperationInfo info) {
                seen.add("operation-start:" + info.subType());
            }

            @Override
            public void onOperationEnd(OperationEndInfo info) {
                seen.add("operation-end:" + info.subType());
            }

            @Override
            public void onUserFunctionStart(UserFunctionStartInfo info) {
                seen.add("function-start:" + info.subType());
            }

            @Override
            public void onUserFunctionEnd(UserFunctionEndInfo info) {
                seen.add("function-end:" + info.subType());
            }
        };
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) ->
                        context.step("reserve", String.class, stepContext -> "done", stepConfig("ReserveStock")),
                DurableConfig.builder().withPlugins(ignored -> plugin).build());

        assertEquals(SUCCEEDED, runner.runUntilComplete("input").getStatus());

        assertTrue(
                seen.containsAll(Set.of(
                        "operation-start:ReserveStock",
                        "operation-end:ReserveStock",
                        "function-start:ReserveStock",
                        "function-end:ReserveStock")),
                () -> "Recorded " + seen);
    }

    static Stream<Arguments> operationsWithSubType() {
        return Stream.of(
                Arguments.of("Step", (BiFunction<DurableContext, String, Object>) (context, subType) ->
                        context.step("operation", String.class, stepContext -> "done", stepConfig(subType))),
                Arguments.of("Callback", (BiFunction<DurableContext, String, Object>) (context, subType) ->
                        context.createCallback("operation", String.class, callbackConfig(subType))),
                Arguments.of("RunInChildContext", (BiFunction<DurableContext, String, Object>) (context, subType) ->
                        context.runInChildContext("operation", String.class, child -> "done", childConfig(subType))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operationsWithSubType")
    void changingASubTypeDuringAnExecutionFailsReplay(
            String defaultSubType, BiFunction<DurableContext, String, Object> operation) {
        for (var changed : List.of("Second", "")) {
            var replayed = changed.isEmpty() ? defaultSubType : changed;
            var subType = new AtomicReference<>("First");
            var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
                operation.apply(context, subType.get());
                return context.createCallback("suspend", String.class).get();
            });
            assertEquals(PENDING, runner.run("input").getStatus());

            subType.set(changed);
            var result = runner.run("input");

            assertEquals(FAILED, result.getStatus());
            var error = result.getError().orElseThrow();
            assertEquals(NonDeterministicExecutionException.class.getName(), error.errorType());
            assertTrue(
                    error.errorMessage().contains("Expected \"First\", got \"" + replayed + "\""),
                    error.errorMessage());
        }
    }

    @Test
    void failedChildContextWithACustomSubTypeStillReportsAChildContextFailure() {
        var caught = new AtomicReference<Class<?>>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            try {
                return context.runInChildContext(
                        "order",
                        String.class,
                        child -> {
                            throw new UnreconstructableException(1, 2);
                        },
                        childConfig("Order"));
            } catch (RuntimeException e) {
                caught.set(e.getClass());
                return "handled";
            }
        });

        var result = runner.runUntilComplete("input");

        assertEquals(SUCCEEDED, result.getStatus());
        assertEquals("Order", result.getOperation("order").getSubtype());
        assertEquals(SUCCEEDED, runner.run("input").getStatus());
        assertEquals(ChildContextFailedException.class, caught.get());
    }

    /** Has no constructor that the SDK can use to rebuild it from a checkpoint. */
    private static class UnreconstructableException extends RuntimeException {
        UnreconstructableException(int first, int second) {
            super("failed " + first + second);
        }
    }

    private static StepConfig stepConfig(String subType) {
        return StepConfig.builder().subType(subType).build();
    }

    private static CallbackConfig callbackConfig(String subType) {
        return CallbackConfig.builder().subType(subType).build();
    }

    private static RunInChildContextConfig childConfig(String subType) {
        return RunInChildContextConfig.builder().subType(subType).build();
    }
}
