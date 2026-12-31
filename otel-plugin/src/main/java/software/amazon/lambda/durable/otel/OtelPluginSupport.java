// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.otel;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.lambda.durable.exception.DurableOperationException;
import software.amazon.lambda.durable.plugin.OperationEndInfo;

/** Shared utilities for the OTel plugins' ADOT Java agent SPI path. */
final class OtelPluginSupport {

    /** Always attempt provider cleanup, retaining the approved plugin-local failure precedence. */
    static void finishWithRootCleanup(Runnable finish, Runnable cleanup) {
        Throwable primary = null;
        try {
            finish.run();
        } catch (Throwable failure) {
            primary = failure;
            throw failure;
        } finally {
            try {
                cleanup.run();
            } catch (Throwable failure) {
                if (primary == null) throw failure;
                if (primary != failure) {
                    if (endFailurePriority(failure) > endFailurePriority(primary)) {
                        failure.addSuppressed(primary);
                        throw failure;
                    }
                    primary.addSuppressed(failure);
                }
            }
        }
    }

    @SuppressWarnings("removal")
    private static int endFailurePriority(Throwable failure) {
        if (failure instanceof VirtualMachineError || failure instanceof ThreadDeath) return 3;
        if (failure instanceof Error && !(failure instanceof LinkageError)) return 2;
        return 1;
    }

    private static final Logger logger = LoggerFactory.getLogger(OtelPluginSupport.class);

    private OtelPluginSupport() {}

    /** Keeps finalization on another thread from consuming an operation owner's eventual scope cleanup. */
    static Scope onOwnerThread(Scope scope) {
        var owner = Thread.currentThread();
        return new Scope() {
            // Only the owner can read or mutate this flag; other threads return before accessing it.
            private boolean closed;

            @Override
            public void close() {
                if (Thread.currentThread() != owner || closed) return;
                closed = true;
                scope.close();
            }
        };
    }

    /** Only the same DurableSampler class copy can consume this loader's parent-context holder. */
    static boolean usesLocalDurableSampler(SdkTracerProvider provider) {
        return provider != null && provider.getSampler() instanceof DurableSampler;
    }

    /** A visible replacement sampler cannot consume our bridge; an opaque agent provider may still need it. */
    static boolean usesDurableSamplingBridge(SdkTracerProvider provider) {
        return provider == null || provider.getSampler().getClass().getName().equals(DurableSampler.class.getName());
    }

    /**
     * Suppresses OTel span export for an already-terminal {@code STEP} replayed with {@code isReplay=true}.
     *
     * <p>{@code UpdatedOperationIds} tracks changes since the previous <em>successful</em> invocation, so a
     * {@code STEP} that completed in an invocation that subsequently failed still arrives with {@code isReplay=true} on
     * retry. Replay state does not establish whether the prior invocation observed the checkpoint response or exported
     * its span, so under best-effort delivery an unobserved terminal checkpoint can leave a missing operation span.
     * Unlike {@code WAIT}, {@code CALLBACK}, and {@code CHAINED_INVOKE}, a {@code STEP} cannot complete externally
     * while suspended, so its replay end event must not produce another operation span.
     */
    static boolean shouldIgnoreReplayEnd(OperationEndInfo info) {
        return info.isReplay() && "STEP".equals(info.type());
    }

    /** Terminal backend status and exception details are independent telemetry signals. */
    static void applyOperationStatus(Span span, OperationEndInfo info) {
        applyOperationStatus(span, info, null);
    }

    static void applyOperationStatus(Span span, OperationEndInfo info, Instant endTimestamp) {
        if (hasOperationErrorDetails(info.error())) {
            span.setStatus(StatusCode.ERROR, info.error().getMessage());
            if (endTimestamp == null || endTimestamp.equals(Instant.EPOCH)) {
                // The SDK treats epoch zero as its current-clock sentinel when ending a span.
                span.recordException(info.error(), operationExceptionAttributes(info.error()));
            } else {
                recordExceptionAt(span, info.error(), endTimestamp);
            }
        } else if (info.error() != null
                || "FAILED".equals(info.status())
                || "TIMED_OUT".equals(info.status())
                || "STOPPED".equals(info.status())) {
            span.setStatus(StatusCode.ERROR);
        } else if (info.error() == null && ("SUCCEEDED".equals(info.status()) || info.status() == null)) {
            // Retain successful statusless virtual operations; unrelated cancellation/nonterminal statuses stay UNSET.
            span.setStatus(StatusCode.OK);
        }
    }

    /** Timestamped public exception event; the provider applies its event attribute limits. */
    private static void recordExceptionAt(Span span, Throwable error, Instant timestamp) {
        if (!span.isRecording()) return;
        var attributes = Attributes.builder();
        var type = error.getClass().getCanonicalName();
        if (type != null) attributes.put("exception.type", type);
        var message = error.getMessage();
        if (message != null) attributes.put("exception.message", message);
        var stacktrace = new StringWriter();
        try (var writer = new PrintWriter(stacktrace)) {
            error.printStackTrace(writer);
        }
        attributes.put("exception.stacktrace", stacktrace.toString());
        attributes.putAll(operationExceptionAttributes(error));
        span.addEvent("exception", attributes.build(), timestamp);
    }

    /** Override only the operation event's type; retain the actual throwable's message and stack diagnostics. */
    private static Attributes operationExceptionAttributes(Throwable error) {
        if (error instanceof DurableOperationException failure) {
            var details = failure.getErrorObject();
            if (details != null
                    && details.errorType() != null
                    && !details.errorType().isBlank()) {
                return Attributes.builder()
                        .put("exception.type", details.errorType())
                        .build();
            }
        }
        return Attributes.empty();
    }

    /** Distinguishes operation telemetry details without changing the SDK's failure notification object. */
    static boolean hasOperationErrorDetails(Throwable error) {
        if (error == null) return false;
        if (error instanceof DurableOperationException failure) {
            var details = failure.getErrorObject();
            if (details != null) {
                return details.errorType() != null
                        || details.errorMessage() != null
                        || details.errorData() != null
                        || details.hasStackTrace()
                        || error.getMessage() != null
                        || error.getCause() != null
                        || error.getSuppressed().length > 0
                        || error.getStackTrace().length > 0;
            }
        }
        // Preserve ordinary/custom Throwable behavior, including wrappers without an ErrorObject.
        return true;
    }

    /** Creates a new DeterministicIdGenerator for the application-side state bridge. */
    static DeterministicIdGenerator createDefaultIdGenerator() {
        return new DeterministicIdGenerator();
    }

    /**
     * Resolves the durable execution's sampling decision for one invocation as a full {@link SamplingResult}, evaluated
     * exactly once. The decision is applied to every durable span of the invocation (Workflow, Invocation, operation,
     * attempt) via {@link DurableSampler}, so the configured sampler is not re-invoked per span and the three-way
     * decision — including {@code RECORD_ONLY} — is preserved rather than reduced to a boolean.
     *
     * <p>Sampling precedence, highest first:
     *
     * <ol>
     *   <li><b>Explicit upstream {@code Sampled}</b> on the propagated header ({@code Sampled=1} /{@code Sampled=0}).
     *       An authoritative backend decision is preserved regardless of the configured sampler;
     *   <li><b>Same-trace ambient span.</b> When no explicit {@code Sampled} is present but a valid ambient span (an
     *       auto-instrumentation Lambda handler span, {@code Span.current()}) is already on the canonical execution
     *       trace, its established decision is followed. The ambient span is a same-trace descendant of the propagated
     *       parent, so its decision is representative of this trace. Its full three-way decision is preserved: a
     *       sampled span yields {@code RECORD_AND_SAMPLE}; an unsampled but recording span yields {@code RECORD_ONLY}
     *       (its spans still reach processors); only an unsampled, non-recording span yields {@code DROP};
     *   <li><b>Application-owned provider: configured sampler, once.</b> When the tracer provider is reachable (the
     *       application-owned provider path), its sampler is read directly and evaluated a single time with
     *       {@code ROOT_CONTEXT} (so a parent-based sampler applies its root policy), the canonical trace ID, span
     *       name, and attributes, and its full result is returned;
     *   <li><b>Java-agent path: defer to the installed sampler.</b> When the provider is not visible
     *       ({@code sdkTracerProvider == null}), this returns {@code null} to defer. It does <em>not</em> reconstruct
     *       the sampler from environment settings: the agent's effective sampler is whatever its autoconfiguration
     *       pipeline finally installs, and another extension's customizer can wrap or replace a recognized configured
     *       sampler, so a reconstruction could disagree with the real delegate. Deferring routes the decision to the
     *       agent-installed {@link DurableSampler}, which consults its actual delegate once per execution, caches the
     *       result by execution ARN and trace ID, and reuses it for the execution's remaining durable spans (see
     *       {@link DurableSampler#shouldSample}). The delegate's decision is honored in full — including a
     *       {@code DROP}/rate-limited outcome — so durable spans are not force-sampled.
     * </ol>
     *
     * <p>For the app-path branches, nothing is persisted across invocations: each invocation recomputes the decision
     * from stable inputs (the canonical trace ID and the upstream {@code Sampled} value), so deterministic samplers
     * reach the same decision on every reinvocation. The ambient-span branch is inherently per-invocation because the
     * ambient span is recreated each invocation, which the shared spec accepts for same-trace ambient membership. On
     * the agent path the delegate is consulted once per execution within a process and cached; the delegate itself (for
     * example a ratio sampler) governs cross-invocation consistency.
     *
     * @param sdkTracerProvider the resolved provider, or null when it is not visible to the application (agent path)
     * @param extracted the context parsed from the propagated header, or null when none is present
     * @param ambientSpan the current ambient span ({@code Span.current()}); its context may be invalid and its
     *     recording state distinguishes RECORD_ONLY from DROP for an unsampled same-trace parent
     * @param canonicalTraceId the canonical execution trace ID (used for the ambient same-trace check and the sampler)
     * @param spanName the span name passed to the sampler
     * @param attributes the attributes the span is started with
     * @return the resolved {@link SamplingResult}, or {@code null} when the first fallback root resolves a visible
     *     replacement's policy or the agent-side {@link DurableSampler} resolves its own delegate
     */
    static SamplingResult resolveSamplingResult(
            SdkTracerProvider sdkTracerProvider,
            ExtractedContext extracted,
            Span ambientSpan,
            String canonicalTraceId,
            String spanName,
            Attributes attributes) {
        // 1. An explicit upstream decision is authoritative.
        if (extracted != null) {
            switch (extracted.sampling()) {
                case SAMPLED:
                    return SamplingResult.recordAndSample();
                case NOT_SAMPLED:
                    return SamplingResult.drop();
                case UNDECIDED:
                    break;
            }
        }
        // 2. No explicit decision: follow a valid same-trace ambient span's established decision. The sampled bit alone
        // cannot distinguish RECORD_ONLY (recording, unsampled) from DROP (not recording, unsampled), so a sampled bit
        // maps to RECORD_AND_SAMPLE, an unsampled-but-recording span maps to RECORD_ONLY (its spans still reach
        // processors), and only an unsampled, non-recording span maps to DROP.
        var ambient = ambientSpan != null ? ambientSpan.getSpanContext() : null;
        if (ambient != null && ambient.isValid() && ambient.getTraceId().equals(canonicalTraceId)) {
            if (ambient.getTraceFlags().isSampled()) {
                return SamplingResult.recordAndSample();
            }
            return ambientSpan.isRecording() ? SamplingResult.recordOnly() : SamplingResult.drop();
        }
        // 3. Resolve a local durable sampler's full result, or a visible replacement's root policy for ancestor flags.
        // A foreign DurableSampler still resolves in its own loader to retain full attributes and trace state.
        // A plain replacement receives no carrier; the provider keeps its normal per-span sampling behavior.
        // A visible plain sampler resolves a fallback ancestor through its actual root span below. Probing it
        // first would consume a stateful policy before any span exists. Preserve the legacy remote-parent path.
        if (sdkTracerProvider != null
                && (usesLocalDurableSampler(sdkTracerProvider)
                        || (!usesDurableSamplingBridge(sdkTracerProvider)
                                && extracted != null
                                && extracted.hasCompleteRemoteParent()))) {
            return sdkTracerProvider
                    .getSampler()
                    .shouldSample(
                            Context.root(),
                            canonicalTraceId,
                            spanName,
                            SpanKind.INTERNAL,
                            attributes,
                            Collections.emptyList());
        }
        // 4. A plain fallback root, or an agent provider not visible from this loader, resolves at span creation. The
        // agent's effective sampler
        // is whatever the autoconfiguration pipeline finally installs — a recognized configured sampler can be wrapped
        // or replaced by another extension's customizer, so it cannot be reliably reconstructed from environment
        // settings here. Return null so the agent-installed DurableSampler consults its actual delegate once per
        // execution and caches the result, honoring the customer's effective policy (including drop/rate-limit).
        return null;
    }

    /**
     * True when the decision records and samples, used to derive the (never-exported) execution-ancestor trace flags. A
     * {@code null} decision is unresolved (deferred to the agent-side sampler); it defaults the ancestor flag to
     * sampled so a parent-based delegate is not biased toward dropping, while the agent-side {@link DurableSampler}
     * still makes the authoritative per-span decision from its real delegate.
     */
    static boolean isSampled(SamplingResult samplingResult) {
        return samplingResult == null
                || samplingResult.getDecision()
                        == io.opentelemetry.sdk.trace.samplers.SamplingDecision.RECORD_AND_SAMPLE;
    }

    /** The tracer provider and tracer resolved from the global OpenTelemetry instance. */
    record ProviderSetup(SdkTracerProvider sdkTracerProvider, Tracer tracer) {}

    /**
     * Tries to resolve the ADOT/global tracer provider without installing OpenTelemetry's no-op global. This is called
     * at invocation start so a plugin constructed before the Java agent finishes initialization can bind later.
     *
     * @param instrumentationName the instrumentation scope name
     * @param pluginName the plugin name used in diagnostics/flush logging
     * @return the resolved provider and tracer, or {@code null} when telemetry must be disabled for this invocation
     */
    static ProviderSetup tryResolveGlobalProvider(String instrumentationName, String pluginName) {
        try {
            return resolveGlobalProvider(instrumentationName, pluginName);
        } catch (LinkageError error) {
            logger.warn(
                    "{} telemetry is disabled for this invocation because the visible OpenTelemetry dependencies "
                            + "are incompatible. Align the OpenTelemetry API, SDK, and Java agent versions.",
                    pluginName,
                    error);
            return null;
        }
    }

    private static ProviderSetup resolveGlobalProvider(String instrumentationName, String pluginName) {
        if (!OtelPluginAutoConfigurationState.isInstalled()) {
            logger.warn(
                    "{} telemetry is disabled for this invocation because "
                            + "OtelPluginAutoConfigurationCustomizerProvider is not installed yet. Provider resolution "
                            + "will be retried on the next invocation. {}",
                    pluginName,
                    javaAgentExtensionsDiagnostic());
            return null;
        }
        if (!supportsGlobalProviderLookup(pluginName)) {
            return null;
        }
        if (!GlobalOpenTelemetry.isSet()) {
            logger.warn(
                    "{} telemetry is disabled for this invocation because GlobalOpenTelemetry is not initialized yet. "
                            + "Provider resolution will be retried on the next invocation.",
                    pluginName);
            return null;
        }

        var tracerProvider = GlobalOpenTelemetry.getOrNoop().getTracerProvider();
        if (tracerProvider == TracerProvider.noop()) {
            logger.warn(
                    "{} telemetry is disabled for this invocation because GlobalOpenTelemetry contains a no-op tracer "
                            + "provider. Provider resolution will be retried on the next invocation.",
                    pluginName);
            return null;
        }

        logger.info(
                "{} initialized from existing GlobalOpenTelemetry tracer provider {}; assuming "
                        + "deterministic span IDs were installed through AutoConfigurationCustomizerProvider",
                pluginName,
                tracerProvider.getClass().getName());
        return new ProviderSetup(
                getSdkTracerProviderForFlush(tracerProvider, pluginName), tracerProvider.get(instrumentationName));
    }

    private static boolean supportsGlobalProviderLookup(String pluginName) {
        try {
            GlobalOpenTelemetry.class.getMethod("isSet");
            GlobalOpenTelemetry.class.getMethod("getOrNoop");
            return true;
        } catch (NoSuchMethodException missingApi) {
            logger.warn(
                    "{} telemetry is disabled for this invocation because the visible OpenTelemetry API lacks {}. "
                            + "Global provider binding requires GlobalOpenTelemetry.isSet() and getOrNoop(); "
                            + "align the API, SDK, and Java agent versions.",
                    pluginName,
                    missingApi.getMessage());
            return false;
        }
    }

    /** Returns the SdkTracerProvider for flushing, or null if the provider is wrapped by the agent classloader. */
    static SdkTracerProvider getSdkTracerProviderForFlush(TracerProvider tracerProvider, String pluginName) {
        if (tracerProvider instanceof SdkTracerProvider sdkTracerProvider) {
            return sdkTracerProvider;
        }
        logger.info(
                "{} forceFlush is not available because GlobalOpenTelemetry provider {} is not an "
                        + "SdkTracerProvider visible to the application class loader; spans will rely on the "
                        + "provider's own flushing.",
                pluginName,
                tracerProvider.getClass().getName());
        return null;
    }

    private static String javaAgentExtensionsDiagnostic() {
        var propertyValue = System.getProperty("otel.javaagent.extensions");
        var environmentValue = System.getenv("OTEL_JAVAAGENT_EXTENSIONS");
        var configuredPath = propertyValue != null ? propertyValue : environmentValue;
        return "otel.javaagent.extensions="
                + (propertyValue != null ? propertyValue : "<unset>")
                + ", OTEL_JAVAAGENT_EXTENSIONS="
                + (environmentValue != null ? environmentValue : "<unset>")
                + ", configured extension path exists="
                + extensionPathExists(configuredPath);
    }

    private static boolean extensionPathExists(String configuredPath) {
        if (configuredPath == null || configuredPath.isBlank()) {
            return false;
        }
        var firstPath = configuredPath.split(",", 2)[0];
        return Files.exists(Path.of(firstPath));
    }
}
