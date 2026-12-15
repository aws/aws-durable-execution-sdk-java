// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private record Invocation(ExecutionStatus status, String result) {}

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
        return new Invocation(output.getStatus(), result.get());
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
