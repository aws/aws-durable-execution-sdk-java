// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.config.CallbackConfig;
import software.amazon.lambda.durable.config.WaitForCallbackConfig;
import software.amazon.lambda.durable.exception.SerDesException;
import software.amazon.lambda.durable.model.ExecutionStatus;
import software.amazon.lambda.durable.serde.JacksonSerDes;
import software.amazon.lambda.durable.serde.SerDes;
import software.amazon.lambda.durable.serde.SerDesContext;
import software.amazon.lambda.durable.testing.LocalDurableTestRunner;

/** Verifies that explicit-ID callbacks use the same result serialization layers as native callbacks. */
@Timeout(60)
class ExplicitIdCallbackSerdesTest {
    private static final String LOGICAL_ID = "explicit-callback";
    private static final String CALLBACK_PAYLOAD = "probe:hello";

    public static class ProbeResult {
        private final String value;

        ProbeResult(String value) {
            this.value = value;
        }

        String value() {
            return value;
        }

        @Override
        public String toString() {
            return getClass().getSimpleName() + "[" + value + "]";
        }
    }

    /** The read-only representation produced by the asymmetric step/default serdes. */
    public static final class ReadOnlyProbeResult extends ProbeResult {
        ReadOnlyProbeResult(String value) {
            super(value);
        }
    }

    /** Adds a bracket on every deserialization so an extra round trip changes the value. */
    static final class PrefixSerDes implements SerDes {
        private final JacksonSerDes delegate = new JacksonSerDes();

        @Override
        public String serialize(Object value) {
            if (value instanceof ProbeResult result) {
                return "probe:" + result.value();
            }
            return delegate.serialize(value);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            if (typeToken.getType().getTypeName().contains("ProbeResult")) {
                return (T) new ProbeResult("[" + data.substring("probe:".length()) + "]");
            }
            return delegate.deserialize(data, typeToken);
        }
    }

    /** Accepts the submitted value and returns the mutable probe result. */
    static final class CallbackSerDes implements SerDes {
        private final JacksonSerDes delegate = new JacksonSerDes();

        @Override
        public String serialize(Object value) {
            if (value instanceof ProbeResult result) {
                return "probe:" + result.value();
            }
            return delegate.serialize(value);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            if (typeToken.getType().getTypeName().contains("ProbeResult")) {
                return (T) new ProbeResult(data.substring("probe:".length()));
            }
            return delegate.deserialize(data, typeToken);
        }
    }

    /**
     * Serializes the mutable result, but deserializes to a read-only subtype that it refuses to serialize again. Native
     * waitForCallback deserializes the stored payload only when the caller reads it, so one round trip works.
     */
    static final class AsymmetricStepSerDes implements SerDes {
        private final JacksonSerDes delegate = new JacksonSerDes();

        @Override
        public String serialize(Object value) {
            if (value instanceof ReadOnlyProbeResult) {
                throw new SerDesException("cannot serialize the read-only result this serdes deserialized");
            }
            if (value instanceof ProbeResult result) {
                return "probe:" + result.value();
            }
            return delegate.serialize(value);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            if (typeToken.getType().getTypeName().contains("ProbeResult")) {
                return (T) new ReadOnlyProbeResult(data.substring("probe:".length()));
            }
            return delegate.deserialize(data, typeToken);
        }
    }

    /**
     * Stores payloads under the supplied context identity and requires the same identity to read them. The serialized
     * form can also be padded past the replay-children threshold.
     */
    static final class ContextBoundSerDes implements SerDes {
        private final JacksonSerDes delegate = new JacksonSerDes();
        private final Map<String, String> store = new ConcurrentHashMap<>();
        private final String padding;

        ContextBoundSerDes(int paddingLength) {
            this.padding = "x".repeat(paddingLength);
        }

        @Override
        public String serialize(Object value) {
            return delegate.serialize(value);
        }

        @Override
        public <T> T deserialize(String data, TypeToken<T> typeToken) {
            return delegate.deserialize(data, typeToken);
        }

        @Override
        public String serialize(Object value, SerDesContext context) {
            var serialized = encode(value);
            store.put(context.entityId(), serialized == null ? "<null>" : serialized);
            return context.entityId() + "|" + padding;
        }

        @Override
        public <T> T deserialize(String data, TypeToken<T> typeToken, SerDesContext context) {
            if (data == null) {
                return null;
            }
            if (!data.startsWith(context.entityId() + "|")) {
                throw new SerDesException("Payload identity does not match " + context.entityId());
            }
            var serialized = store.get(context.entityId());
            if (serialized == null) {
                throw new SerDesException("No payload bound to " + context.entityId());
            }
            return "<null>".equals(serialized) ? null : decode(serialized, typeToken);
        }

        private String encode(Object value) {
            if (value instanceof Throwable throwable) {
                return "throwable|" + throwable.getClass().getName() + "|" + throwable.getMessage();
            }
            return delegate.serialize(value);
        }

        @SuppressWarnings("unchecked")
        private <T> T decode(String serialized, TypeToken<T> typeToken) {
            if (serialized.startsWith("throwable|")) {
                var parts = serialized.split("\\|", 3);
                try {
                    var exceptionClass = Class.forName(parts[1]);
                    return (T) exceptionClass.getConstructor(String.class).newInstance(parts[2]);
                } catch (ReflectiveOperationException e) {
                    return (T) new RuntimeException(parts[2], e);
                }
            }
            return delegate.deserialize(serialized, typeToken);
        }
    }

    private record Invocation(ExecutionStatus status, String result, boolean replayChildren) {}

    private record Run(Invocation live, Invocation replay) {}

    @Test
    void nonIdempotentSerdesMatchesNativeOnLiveRunAndReplay() {
        var nativeRun = runScenario(true, new PrefixSerDes(), new PrefixSerDes());
        var explicitRun = runScenario(false, new PrefixSerDes(), new PrefixSerDes());

        assertEquals(nativeRun, explicitRun);
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.live().status());
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.replay().status());
        assertEquals("ProbeResult[[[hello]]]", explicitRun.live().result());
        assertEquals("ProbeResult[[[hello]]]", explicitRun.replay().result());
    }

    @Test
    void asymmetricSerdesMatchesNativeOnLiveRunAndReplay() {
        var nativeRun = runScenario(true, new AsymmetricStepSerDes(), new CallbackSerDes());
        var explicitRun = runScenario(false, new AsymmetricStepSerDes(), new CallbackSerDes());

        assertEquals(nativeRun, explicitRun);
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.live().status());
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.replay().status());
        assertEquals("ReadOnlyProbeResult[hello]", explicitRun.live().result());
        assertEquals("ReadOnlyProbeResult[hello]", explicitRun.replay().result());
    }

    @Test
    void largeResultMatchesNativeOnLiveRunAndReplay() {
        var largePayload = "x".repeat(256 * 1024 + 100);
        var nativeRun = runLargeScenario(true, largePayload);
        var explicitRun = runLargeScenario(false, largePayload);

        assertEquals(nativeRun, explicitRun);
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.live().status());
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.replay().status());
        assertEquals(largePayload, explicitRun.live().result());
        assertEquals(largePayload, explicitRun.replay().result());
    }

    @Test
    void contextBoundSerdesMatchesNativeOnLiveRunAndReplay() {
        var nativeRun = runContextBoundScenario(true, "hello", 0);
        var explicitRun = runContextBoundScenario(false, "hello", 0);

        assertEquals(nativeRun, explicitRun);
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.live().status());
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.replay().status());
        assertEquals("hello", explicitRun.live().result());
        assertEquals("hello", explicitRun.replay().result());
        assertFalse(explicitRun.live().replayChildren());
        assertFalse(explicitRun.replay().replayChildren());
    }

    @Test
    void contextBoundSerdesMatchesNativeForReplayChildrenOnLiveRunAndReplay() {
        var largePayload = "x".repeat(256 * 1024 + 100);
        var nativeRun = runContextBoundScenario(true, largePayload, 256 * 1024 + 100);
        var explicitRun = runContextBoundScenario(false, largePayload, 256 * 1024 + 100);

        assertEquals(nativeRun, explicitRun);
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.live().status());
        assertEquals(ExecutionStatus.SUCCEEDED, explicitRun.replay().status());
        assertEquals(largePayload, explicitRun.live().result());
        assertEquals(largePayload, explicitRun.replay().result());
        assertTrue(explicitRun.live().replayChildren());
        assertTrue(explicitRun.replay().replayChildren());
    }

    @Test
    void contextBoundSerdesFailureMatchesNativeOnLiveRunAndReplay() {
        var nativeRun = runContextBoundFailureScenario(true);
        var explicitRun = runContextBoundFailureScenario(false);

        assertEquals(nativeRun, explicitRun);
        assertTrue(nativeRun.live().contains("SerDesException"));
        assertTrue(nativeRun.replay().contains("SerDesException"));
    }

    private record FailureRun(String live, String replay) {}

    private static FailureRun runContextBoundFailureScenario(boolean nativePath) {
        var callbackId = new AtomicReference<String>();
        var failures = new ArrayList<Throwable>();
        var handlerSerDes = new ContextBoundSerDes(0);
        var callbackSerDes = new JacksonSerDes();
        var config = DurableConfig.builder().withSerDes(handlerSerDes).build();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> {
                    try {
                        var waitConfig = WaitForCallbackConfig.builder()
                                .callbackConfig(CallbackConfig.builder()
                                        .serDes(callbackSerDes)
                                        .build())
                                .build();
                        if (nativePath) {
                            context.waitForCallback(
                                    "work", String.class, (id, stepContext) -> callbackId.set(id), waitConfig);
                        } else {
                            ((DurableContextImpl) context)
                                    .waitForCallbackAsyncWithExplicitId(
                                            LOGICAL_ID,
                                            "work",
                                            TypeToken.get(String.class),
                                            (id, stepContext) -> callbackId.set(id),
                                            waitConfig)
                                    .get();
                        }
                        return "ok";
                    } catch (RuntimeException | Error failure) {
                        failures.add(failure);
                        throw failure;
                    }
                },
                config);

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.completeCallback(callbackId.get(), "{");

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        var live = describeFailure(failures.get(failures.size() - 1));
        failures.clear();

        assertEquals(ExecutionStatus.FAILED, runner.run("input").getStatus());
        var replay = describeFailure(failures.get(0));
        return new FailureRun(live, replay);
    }

    private static String describeFailure(Throwable failure) {
        var parts = new ArrayList<String>();
        var current = failure;
        var depth = 0;
        while (current != null && depth < 8) {
            parts.add(current.getClass().getName() + ": " + current.getMessage());
            current = current.getCause();
            depth++;
        }
        return String.join(" <- ", parts);
    }

    private static Run runContextBoundScenario(boolean nativePath, String payload, int paddingLength) {
        var callbackId = new AtomicReference<String>();
        var result = new AtomicReference<String>();
        var handlerSerDes = new ContextBoundSerDes(paddingLength);
        var callbackSerDes = new JacksonSerDes();
        var config = DurableConfig.builder().withSerDes(handlerSerDes).build();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> {
                    var waitConfig = WaitForCallbackConfig.builder()
                            .callbackConfig(CallbackConfig.builder()
                                    .serDes(callbackSerDes)
                                    .build())
                            .build();
                    String callbackResult = nativePath
                            ? context.waitForCallback(
                                    "work", String.class, (id, stepContext) -> callbackId.set(id), waitConfig)
                            : ((DurableContextImpl) context)
                                    .waitForCallbackAsyncWithExplicitId(
                                            LOGICAL_ID,
                                            "work",
                                            TypeToken.get(String.class),
                                            (id, stepContext) -> callbackId.set(id),
                                            waitConfig)
                                    .get();
                    result.set(callbackResult);
                    return "ok";
                },
                config);

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.completeCallback(callbackId.get(), callbackSerDes.serialize(payload));

        var live = invoke(runner, result);
        var replay = invoke(runner, result);
        return new Run(live, replay);
    }

    private static Run runScenario(boolean nativePath, SerDes handlerSerDes, SerDes callbackSerDes) {
        var callbackId = new AtomicReference<String>();
        var result = new AtomicReference<String>();
        var config = DurableConfig.builder().withSerDes(handlerSerDes).build();
        var runner = LocalDurableTestRunner.create(
                String.class,
                (input, context) -> {
                    var waitConfig = WaitForCallbackConfig.builder()
                            .callbackConfig(CallbackConfig.builder()
                                    .serDes(callbackSerDes)
                                    .build())
                            .build();
                    ProbeResult callbackResult = nativePath
                            ? context.waitForCallback(
                                    "work", ProbeResult.class, (id, stepContext) -> callbackId.set(id), waitConfig)
                            : ((DurableContextImpl) context)
                                    .waitForCallbackAsyncWithExplicitId(
                                            LOGICAL_ID,
                                            "work",
                                            TypeToken.get(ProbeResult.class),
                                            (id, stepContext) -> callbackId.set(id),
                                            waitConfig)
                                    .get();
                    result.set(String.valueOf(callbackResult));
                    return "ok";
                },
                config);

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.completeCallback(callbackId.get(), CALLBACK_PAYLOAD);

        var live = invoke(runner, result);
        var replay = invoke(runner, result);
        return new Run(live, replay);
    }

    private static Invocation invoke(LocalDurableTestRunner<String, String> runner, AtomicReference<String> result) {
        result.set(null);
        var output = runner.run("input");
        var replayChildren = output.getOperations().stream()
                .anyMatch(operation -> operation.getContextDetails() != null
                        && Boolean.TRUE.equals(operation.getContextDetails().replayChildren()));
        return new Invocation(output.getStatus(), result.get(), replayChildren);
    }

    private static Run runLargeScenario(boolean nativePath, String payload) {
        var callbackId = new AtomicReference<String>();
        var result = new AtomicReference<String>();
        var runner = LocalDurableTestRunner.create(String.class, (input, context) -> {
            var waitConfig = WaitForCallbackConfig.builder().build();
            String callbackResult = nativePath
                    ? context.waitForCallback("work", String.class, (id, stepContext) -> callbackId.set(id), waitConfig)
                    : ((DurableContextImpl) context)
                            .waitForCallbackAsyncWithExplicitId(
                                    LOGICAL_ID,
                                    "work",
                                    TypeToken.get(String.class),
                                    (id, stepContext) -> callbackId.set(id),
                                    waitConfig)
                            .get();
            result.set(callbackResult);
            return "ok";
        });

        assertEquals(ExecutionStatus.PENDING, runner.run("input").getStatus());
        runner.completeCallback(callbackId.get(), new JacksonSerDes().serialize(payload));

        var live = invoke(runner, result);
        var replay = invoke(runner, result);
        return new Run(live, replay);
    }
}
