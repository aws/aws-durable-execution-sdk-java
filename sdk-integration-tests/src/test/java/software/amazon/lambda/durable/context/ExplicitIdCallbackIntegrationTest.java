// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.services.lambda.model.ErrorObject;
import software.amazon.awssdk.services.lambda.model.OperationType;
import software.amazon.lambda.durable.StepContext;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.WaitForCallbackConfig;
import software.amazon.lambda.durable.exception.CallbackFailedException;
import software.amazon.lambda.durable.exception.CallbackSubmitterException;
import software.amazon.lambda.durable.exception.CallbackTimeoutException;
import software.amazon.lambda.durable.execution.OperationIdGenerator;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

/** Verifies explicit-ID callback failures against the native wait-for-callback failure types. */
@Timeout(30)
class ExplicitIdCallbackIntegrationTest {
    private static final String LOGICAL_ID = "explicit-callback";
    private static final ErrorObject CALLBACK_ERROR = ErrorObject.builder()
            .errorType("ValidationError")
            .errorMessage("Invalid input data")
            .stackTrace(List.of("com.example.Service|validate|Service.java|42"))
            .build();

    @Test
    void explicitCallbackUsesSingleWaitForCallbackContext() {
        var callbackId = new AtomicReference<String>();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> ((DurableContextImpl) context)
                        .waitForCallbackAsyncWithExplicitId(
                                LOGICAL_ID,
                                "work",
                                TypeToken.get(String.class),
                                (id, stepContext) -> callbackId.set(id),
                                WaitForCallbackConfig.builder().build())
                        .get());

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.completeCallback(callbackId.get(), "\"approved\"");
        var result = runner.runUntilComplete("input");

        assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
        var operations = result.getOperations();
        var contexts = operations.stream()
                .filter(operation -> operation.getType() == OperationType.CONTEXT)
                .toList();
        assertEquals(1, contexts.size());
        var waitContext = contexts.get(0);
        assertEquals(OperationIdGenerator.hashOperationId(LOGICAL_ID), waitContext.getId());
        assertEquals("WaitForCallback", waitContext.getSubtype());
        assertEquals("work", waitContext.getName());

        var callback = operations.stream()
                .filter(operation -> operation.getType() == OperationType.CALLBACK)
                .findFirst()
                .orElseThrow();
        assertEquals("work-callback", callback.getName());

        var submitter = operations.stream()
                .filter(operation -> operation.getType() == OperationType.STEP)
                .findFirst()
                .orElseThrow();
        assertEquals("work-submitter", submitter.getName());
    }

    @Test
    void externalFailureMatchesNativeOnLiveRunAndReplay() {
        var nativeTypes = externalFailure(true);
        var explicitTypes = externalFailure(false);

        assertEquals(CallbackFailedException.class, explicitTypes.get(0));
        assertEquals(nativeTypes, explicitTypes);
    }

    @Test
    void timeoutMatchesNativeOnLiveRunAndReplay() {
        var nativeTypes = timeout(true);
        var explicitTypes = timeout(false);

        assertEquals(CallbackTimeoutException.class, explicitTypes.get(0));
        assertEquals(nativeTypes, explicitTypes);
    }

    @Test
    void submitterFailureMatchesNativeOnLiveRunAndReplay() {
        var nativeTypes = submitterFailure(true);
        var explicitTypes = submitterFailure(false);

        assertEquals(CallbackSubmitterException.class, explicitTypes.get(0));
        assertEquals(nativeTypes, explicitTypes);
    }

    @Test
    void resultDeserializationFailureMatchesNativeOnLiveRunAndReplay() {
        var nativeTypes = resultDeserializationFailure(true);
        var explicitTypes = resultDeserializationFailure(false);

        assertEquals(nativeTypes, explicitTypes);
    }

    private static List<Class<?>> externalFailure(boolean nativePath) {
        var callbackId = new AtomicReference<String>();
        var failures = new ArrayList<Throwable>();
        var runner = runner(nativePath, (id, stepContext) -> callbackId.set(id), failures);

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.failCallback(callbackId.get(), CALLBACK_ERROR);
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        var liveType = failures.get(0).getClass();
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        return List.of(liveType, failures.get(0).getClass());
    }

    private static List<Class<?>> timeout(boolean nativePath) {
        var callbackId = new AtomicReference<String>();
        var failures = new ArrayList<Throwable>();
        var runner = runner(nativePath, (id, stepContext) -> callbackId.set(id), failures);

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.timeoutCallback(callbackId.get());
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        var liveType = failures.get(0).getClass();
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        return List.of(liveType, failures.get(0).getClass());
    }

    private static List<Class<?>> submitterFailure(boolean nativePath) {
        var failures = new ArrayList<Throwable>();
        var runner = runner(
                nativePath,
                (id, stepContext) -> {
                    throw NonReconstructibleSubmitterException.create();
                },
                failures);

        assertEquals(ExecutionStatus.FAILED, runner.runUntilComplete("input").getStatus());
        assertFalse(failures.isEmpty());
        var liveType = failures.get(failures.size() - 1).getClass();
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        return List.of(liveType, failures.get(0).getClass());
    }

    private static List<Class<?>> resultDeserializationFailure(boolean nativePath) {
        var callbackId = new AtomicReference<String>();
        var failures = new ArrayList<Throwable>();
        var runner = runner(nativePath, (id, stepContext) -> callbackId.set(id), failures);

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.completeCallback(callbackId.get(), "{");
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        var liveType = failures.get(0).getClass();
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        return List.of(liveType, failures.get(0).getClass());
    }

    private static LocalDurableTestRunner<String, String> runner(
            boolean nativePath, BiConsumer<String, StepContext> submitter, List<Throwable> failures) {
        return LocalDurableTestRunner.create(String.class, (input, context) -> {
            try {
                if (nativePath) {
                    return context.waitForCallback("work", String.class, submitter);
                }
                return ((DurableContextImpl) context)
                        .waitForCallbackAsyncWithExplicitId(
                                LOGICAL_ID,
                                "work",
                                TypeToken.get(String.class),
                                submitter,
                                WaitForCallbackConfig.builder().build())
                        .get();
            } catch (RuntimeException | Error failure) {
                failures.add(failure);
                throw failure;
            }
        });
    }

    /** Jackson cannot deserialize this exception because its only constructor is private. */
    public static final class NonReconstructibleSubmitterException extends RuntimeException {
        private final int code;

        private NonReconstructibleSubmitterException(int code) {
            super("submitter failed");
            this.code = code;
        }

        public static NonReconstructibleSubmitterException create() {
            return new NonReconstructibleSubmitterException(42);
        }

        public int getCode() {
            return code;
        }
    }
}
