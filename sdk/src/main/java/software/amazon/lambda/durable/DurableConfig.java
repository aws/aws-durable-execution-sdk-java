// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider;
import software.amazon.awssdk.core.SdkSystemSetting;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.LambdaClientBuilder;
import software.amazon.awssdk.services.lambda.model.GetDurableExecutionStateRequest;
import software.amazon.lambda.durable.client.DurableExecutionClient;
import software.amazon.lambda.durable.client.LambdaDurableFunctionsClient;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.logging.LoggerConfig;
import software.amazon.lambda.durable.plugin.DurableExecutionPluginFactory;
import software.amazon.lambda.durable.plugin.PluginRunner;
import software.amazon.lambda.durable.retry.PollingStrategies;
import software.amazon.lambda.durable.retry.PollingStrategy;
import software.amazon.lambda.durable.retry.RetryStrategies;
import software.amazon.lambda.durable.retry.RetryStrategy;
import software.amazon.lambda.durable.serde.JacksonSerDes;
import software.amazon.lambda.durable.serde.SerDes;

/**
 * Configuration for DurableHandler initialization. This class provides a builder pattern for configuring SDK components
 * including LambdaClient, SerDes, and ExecutorService.
 *
 * <p>Configuration is initialized once during Lambda cold start and remains immutable throughout the execution
 * lifecycle.
 *
 * <p>Example usage with default settings:
 *
 * <pre>{@code
 * @Override
 * protected DurableConfig createConfiguration() {
 *     return DurableConfig.builder()
 *         .withDurableExecutionClient(customClient)
 *         .withSerDes(customSerDes)
 *         .build();
 * }
 * }</pre>
 *
 * <p>Example usage with custom Lambda client:
 *
 * <pre>{@code
 * @Override
 * protected DurableConfig createConfiguration() {
 *     LambdaClientBuilder lambdaClientBuilder = LambdaClient.builder()
 *         .region(Region.US_WEST_2)
 *         .credentialsProvider(ProfileCredentialsProvider.create("my-profile"));
 *
 *     return DurableConfig.builder()
 *         .withLambdaClientBuilder(lambdaClientBuilder)
 *         .build();
 * }
 * }</pre>
 */
public final class DurableConfig {
    private static final Logger logger = LoggerFactory.getLogger(DurableConfig.class);

    /**
     * Default AWS region used when AWS_REGION environment variable is not set. This prevents initialization failures in
     * testing environments where AWS credentials may not be configured. In production Lambda environments, AWS_REGION
     * is always set by the Lambda runtime.
     */
    private static final String DEFAULT_REGION = "us-east-1";

    private static final String VERSION_FILE = "/version.prop";
    private static final String PROJECT_VERSION = getProjectVersion(VERSION_FILE);
    private static final String USER_AGENT_SUFFIX = "aws-durable-execution-sdk-java/" + PROJECT_VERSION;

    /**
     * A default ExecutorService for running user-defined operations. Uses a cached thread pool with daemon threads by
     * default.
     *
     * <p>This executor is used exclusively for user operations. Internal SDK coordination uses the
     * InternalExecutor::INSTANCE
     */
    private static final ExecutorService DEFAULT_USER_THREAD_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setName("durable-exec-" + t.getId());
        t.setDaemon(true);
        return t;
    });

    private final DurableExecutionClient durableExecutionClient;
    private final SerDes serDes;
    private final ExecutorService executorService;
    private final LoggerConfig loggerConfig;
    private final PollingStrategy pollingStrategy;
    private final Duration checkpointDelay;
    private final boolean deserializeAfterSerialization;
    private final boolean checkpointEmptyMap;
    private final StepSemantics defaultStepSemantics;
    private final RetryStrategy defaultRetryStrategy;
    private final List<DurableExecutionPluginFactory> pluginFactories;

    private DurableConfig(Builder builder) {
        this.pluginFactories = builder.loadDynamicPlugins
                ? DynamicPluginLoader.loadConfiguredPluginFactories(builder.pluginFactories)
                : List.copyOf(builder.pluginFactories);
        PluginRunner.validateExclusiveGroups(this.pluginFactories);
        this.durableExecutionClient = Objects.requireNonNullElseGet(
                builder.durableExecutionClient, DurableConfig::createDefaultDurableExecutionClient);
        this.serDes = Objects.requireNonNullElseGet(builder.serDes, JacksonSerDes::new);
        this.executorService =
                Objects.requireNonNullElseGet(builder.executorService, DurableConfig::createDefaultExecutor);
        this.loggerConfig = Objects.requireNonNullElseGet(builder.loggerConfig, LoggerConfig::defaults);
        this.pollingStrategy = Objects.requireNonNullElse(builder.pollingStrategy, PollingStrategies.Presets.DEFAULT);
        this.checkpointDelay = Objects.requireNonNullElseGet(builder.checkpointDelay, () -> Duration.ofSeconds(0));
        this.deserializeAfterSerialization = builder.deserializeAfterSerialization;
        this.checkpointEmptyMap = builder.checkpointEmptyMap;
        this.defaultStepSemantics =
                Objects.requireNonNullElse(builder.defaultStepSemantics, StepSemantics.AT_LEAST_ONCE);
        this.defaultRetryStrategy =
                Objects.requireNonNullElse(builder.defaultRetryStrategy, RetryStrategies.Presets.DEFAULT);

        validateConfiguration();
    }

    /**
     * Creates a DurableConfig with default settings. Uses default DurableExecutionClient and JacksonSerDes.
     *
     * @return DurableConfig with default configuration
     */
    public static DurableConfig defaultConfig() {
        return new Builder().build();
    }

    /**
     * Creates a new builder for DurableConfig.
     *
     * @return Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Gets the configured DurableExecutionClient.
     *
     * @return DurableExecutionClient instance
     */
    public DurableExecutionClient getDurableExecutionClient() {
        return durableExecutionClient;
    }

    /**
     * Gets the configured SerDes.
     *
     * @return SerDes instance
     */
    public SerDes getSerDes() {
        return serDes;
    }

    /**
     * Gets the configured ExecutorService.
     *
     * @return ExecutorService instance (never null)
     */
    public ExecutorService getExecutorService() {
        return executorService;
    }

    /**
     * Gets the configured LoggerConfig.
     *
     * @return LoggerConfig instance (never null)
     */
    public LoggerConfig getLoggerConfig() {
        return loggerConfig;
    }

    /**
     * Gets the polling strategy.
     *
     * @return PollingStrategy instance (never null)
     */
    public PollingStrategy getPollingStrategy() {
        return pollingStrategy;
    }

    /**
     * Gets the configured checkpoint delay.
     *
     * @return the checkpoint delay duration
     */
    public Duration getCheckpointDelay() {
        return checkpointDelay;
    }

    /**
     * Gets whether serialized operation data should be deserialized immediately after serialization.
     *
     * <p>When enabled, the SDK returns deserialized operation results so first execution matches replay, and validates
     * serialized exceptions before checkpointing them. Defaults to true, and custom SerDes implementations are still
     * expected to be round-trip safe even if this behavior is disabled.
     *
     * @return true when serialized data should be deserialized immediately
     */
    public boolean shouldDeserializeAfterSerialization() {
        return deserializeAfterSerialization;
    }

    /**
     * Whether an empty map operation should emit START and SUCCEED checkpoints. Defaults to not checkpointing; this
     * default and the flag are expected to be removed in a future major version.
     *
     * @return true when empty maps should be checkpointed
     */
    public boolean shouldCheckpointEmptyMap() {
        return checkpointEmptyMap;
    }

    /**
     * Gets the semantics of every step in the execution that does not set its own. Defaults to
     * {@link StepSemantics#AT_LEAST_ONCE}.
     *
     * @return the default step semantics (never null)
     */
    public StepSemantics getDefaultStepSemantics() {
        return defaultStepSemantics;
    }

    /**
     * Gets the retry strategy of every step in the execution that does not set its own. Defaults to
     * {@link RetryStrategies.Presets#DEFAULT}.
     *
     * @return the default retry strategy (never null)
     */
    public RetryStrategy getDefaultRetryStrategy() {
        return defaultRetryStrategy;
    }

    /**
     * Gets the plugin factories registered via the builder or loaded dynamically, in dispatch order.
     *
     * <p>Each factory is called once per Lambda invocation to create that invocation's plugin instance; the SDK never
     * shares a plugin instance across invocations.
     *
     * @return immutable list of plugin factories (never null, possibly empty)
     */
    public List<DurableExecutionPluginFactory> getPluginFactories() {
        return pluginFactories;
    }

    /**
     * Copies effective factory registrations without repeating environment discovery.
     *
     * <p>The copied builder never performs dynamic discovery, including after {@code withPlugins} replaces its complete
     * factory list. Calling {@code withPlugins()} removes all factories. Use {@link #builder()} for a fresh
     * configuration that reads {@code DURABLE_EXECUTION_PLUGINS}.
     */
    public Builder toBuilder() {
        var builder = new Builder()
                .withDurableExecutionClient(durableExecutionClient)
                .withSerDes(serDes)
                .withExecutorService(executorService)
                .withLoggerConfig(loggerConfig)
                .withPollingStrategy(pollingStrategy)
                .withCheckpointDelay(checkpointDelay)
                .withDeserializeAfterSerialization(deserializeAfterSerialization)
                .withCheckpointEmptyMap(checkpointEmptyMap)
                .withDefaultStepSemantics(defaultStepSemantics)
                .withDefaultRetryStrategy(defaultRetryStrategy);
        builder.pluginFactories = new ArrayList<>(pluginFactories);
        builder.loadDynamicPlugins = false;
        return builder;
    }

    public void validateConfiguration() {
        if (getDurableExecutionClient() == null) {
            throw new IllegalStateException("DurableExecutionClient configuration failed");
        }
        if (getSerDes() == null) {
            throw new IllegalStateException("SerDes configuration failed");
        }
        if (getExecutorService() == null) {
            throw new IllegalStateException("ExecutorService configuration failed");
        }
    }

    /**
     * Creates a default DurableExecutionClient with production LambdaClient. Uses
     * EnvironmentVariableCredentialsProvider and region from AWS_REGION. If AWS_REGION is not set, defaults to
     * us-east-1 to avoid initialization failures in testing environments.
     *
     * @return Default DurableExecutionClient instance
     */
    private static DurableExecutionClient createDefaultDurableExecutionClient() {
        logger.debug("Creating default DurableExecutionClient");
        var region = System.getenv(SdkSystemSetting.AWS_REGION.environmentVariable());
        if (region == null || region.isEmpty()) {
            region = DEFAULT_REGION;
            logger.debug("AWS_REGION not set, defaulting to: {}", region);
        }

        var lambdaClient = addUserAgentSuffix(LambdaClient.builder()
                        .credentialsProvider(EnvironmentVariableCredentialsProvider.create())
                        .region(Region.of(region)))
                .build();

        try {
            // Make a dummy call to prime the SDK client. This leads to faster first call times because the HTTP client
            // is already warmed up when the handler executes. More details, see here:
            // https://github.com/aws/aws-sdk-java-v2/issues/1340
            // https://github.com/aws/aws-sdk-java-v2/issues/3801
            lambdaClient.getDurableExecutionState(GetDurableExecutionStateRequest.builder()
                    .checkpointToken("dummyToken")
                    .durableExecutionArn(String.format(
                            "arn:aws:lambda:%s:123456789012:function:dummy:$LATEST/durable-execution/a0c9cbab-3de6-49ea-8630-0ef3bb4874e4/ed8a29c0-6216-3f4a-ad2e-24e2ad70b2d6",
                            region))
                    .maxItems(0)
                    .build());
        } catch (Exception e) {
            // Ignore exceptions since this is a dummy call to prime the SDK client for faster startup times
        }

        logger.debug("Default DurableExecutionClient created for region: {}", region);
        return new LambdaDurableFunctionsClient(lambdaClient);
    }

    static LambdaClientBuilder addUserAgentSuffix(LambdaClientBuilder builder) {
        return builder.overrideConfiguration(builder.overrideConfiguration().toBuilder()
                .putAdvancedOption(SdkAdvancedClientOption.USER_AGENT_SUFFIX, USER_AGENT_SUFFIX)
                .build());
    }

    private static String getProjectVersion(String versionFile) {
        InputStream stream = DurableConfig.class.getResourceAsStream(versionFile);
        if (stream == null) {
            return "UNKNOWN";
        }
        Properties props = new Properties();
        try {
            props.load(stream);
            stream.close();
            return (String) props.get("version");
        } catch (IOException e) {
            return "UNKNOWN";
        }
    }

    /**
     * Creates a default ExecutorService for running user-defined operations. Uses a cached thread pool with daemon
     * threads by default.
     *
     * <p>This executor is used exclusively for user operations. Internal SDK coordination uses the common ForkJoinPool.
     *
     * @return Default ExecutorService instance
     */
    private static ExecutorService createDefaultExecutor() {
        logger.debug("Creating default ExecutorService");
        return DEFAULT_USER_THREAD_POOL;
    }

    /** Builder for DurableConfig. Provides fluent API for configuring SDK components. */
    public static final class Builder {
        private DurableExecutionClient durableExecutionClient;
        private SerDes serDes;
        private ExecutorService executorService;
        private LoggerConfig loggerConfig;
        private PollingStrategy pollingStrategy;
        private Duration checkpointDelay;
        private boolean deserializeAfterSerialization = true;
        private boolean checkpointEmptyMap = false;
        private StepSemantics defaultStepSemantics;
        private RetryStrategy defaultRetryStrategy;
        private List<DurableExecutionPluginFactory> pluginFactories = new ArrayList<>();
        private boolean loadDynamicPlugins = true;

        public Builder() {}

        /**
         * Sets a custom LambdaClient for production use. Use this method to customize the AWS SDK client with specific
         * regions, credentials, timeouts, or retry policies.
         *
         * <p>Example:
         *
         * <pre>{@code
         * LambdaClientBuilder lambdaClientBuilder = LambdaClient.builder()
         *     .region(Region.US_WEST_2)
         *     .credentialsProvider(ProfileCredentialsProvider.create("my-profile"));
         *
         * DurableConfig.builder()
         *     .withLambdaClientBuilder(lambdaClientBuilder)
         *     .build();
         * }</pre>
         *
         * @param lambdaClientBuilder Custom LambdaClientBuilder instance
         * @return This builder
         * @throws NullPointerException if lambdaClient is null
         */
        public Builder withLambdaClientBuilder(LambdaClientBuilder lambdaClientBuilder) {
            Objects.requireNonNull(lambdaClientBuilder, "LambdaClient cannot be null");
            this.durableExecutionClient = new LambdaDurableFunctionsClient(
                    addUserAgentSuffix(lambdaClientBuilder).build());
            return this;
        }

        /**
         * Sets a custom DurableExecutionClient.
         *
         * <p><b>Note:</b> This method is primarily intended for testing with mock clients (e.g.,
         * {@code LocalMemoryExecutionClient}). For production use with a custom AWS SDK client, prefer
         * {@link #withLambdaClientBuilder(LambdaClientBuilder)}.
         *
         * @param durableExecutionClient Custom DurableExecutionClient instance
         * @return This builder
         * @throws NullPointerException if durableExecutionClient is null
         */
        public Builder withDurableExecutionClient(DurableExecutionClient durableExecutionClient) {
            this.durableExecutionClient =
                    Objects.requireNonNull(durableExecutionClient, "DurableExecutionClient cannot be null");
            return this;
        }

        /**
         * Sets a custom SerDes implementation.
         *
         * @param serDes Custom SerDes instance
         * @return This builder
         * @throws NullPointerException if serDes is null
         */
        public Builder withSerDes(SerDes serDes) {
            this.serDes = Objects.requireNonNull(serDes, "SerDes cannot be null");
            return this;
        }

        /**
         * Sets a custom ExecutorService for running user-defined operations. If not set, a default cached thread pool
         * will be created.
         *
         * <p>This executor is used exclusively for running user-defined operations. Internal SDK coordination (polling,
         * checkpointing) uses the SDK InternalExecutor thread pool and is not affected by this setting.
         *
         * @param executorService Custom ExecutorService instance
         * @return This builder
         */
        public Builder withExecutorService(ExecutorService executorService) {
            this.executorService = executorService;
            return this;
        }

        /**
         * Sets a custom LoggerConfig. If not set, defaults to suppressing replay logs.
         *
         * @param loggerConfig Custom LoggerConfig instance
         * @return This builder
         */
        public Builder withLoggerConfig(LoggerConfig loggerConfig) {
            this.loggerConfig = Objects.requireNonNull(loggerConfig, "LoggerConfig cannot be null");
            return this;
        }

        /**
         * Sets the polling strategy. If not set, defaults to 1 second with full jitter and 2x backoff.
         *
         * @param pollingStrategy Custom PollingStrategy instance
         * @return This builder
         */
        public Builder withPollingStrategy(PollingStrategy pollingStrategy) {
            // No validation - polling intervals can be less than 1 second (e.g., 200ms with backoff)
            this.pollingStrategy = pollingStrategy;
            return this;
        }

        /**
         * Sets how often the SDK checkpoints updates to backend. If not set, defaults to 0, SDK will checkpoint the
         * updates as soon as possible.
         *
         * @param duration the checkpoint delay in Duration
         * @return This builder
         */
        public Builder withCheckpointDelay(Duration duration) {
            this.checkpointDelay = duration;
            return this;
        }

        /**
         * Controls whether the SDK immediately deserializes serialized operation data after serialization.
         *
         * <p>This is enabled by default. When enabled, operation results are returned after a SerDes round-trip so
         * first execution returns the same value shape as replay, and exceptions are checked before checkpointing.
         *
         * @param deserializeAfterSerialization true to deserialize serialized data immediately
         * @return This builder
         */
        public Builder withDeserializeAfterSerialization(boolean deserializeAfterSerialization) {
            this.deserializeAfterSerialization = deserializeAfterSerialization;
            return this;
        }

        /**
         * Controls whether an empty map operation emits START and SUCCEED checkpoints. Defaults to not checkpointing,
         * which leaves the operation out of the durable execution history. This default and the flag are expected to be
         * removed in a future major version.
         *
         * @param checkpointEmptyMap true to checkpoint empty maps
         * @return This builder
         */
        public Builder withCheckpointEmptyMap(boolean checkpointEmptyMap) {
            this.checkpointEmptyMap = checkpointEmptyMap;
            return this;
        }

        /**
         * Sets the semantics of every step in the execution that does not set its own, including steps in child
         * contexts, map and parallel items, and steps that the SDK creates, such as the submitter step of
         * {@code waitForCallback}. A step's own {@link software.amazon.lambda.durable.config.StepConfig} semantics
         * wins. If not set, defaults to {@link StepSemantics#AT_LEAST_ONCE}.
         *
         * @param defaultStepSemantics the semantics for steps that do not set their own
         * @return This builder
         */
        public Builder withDefaultStepSemantics(StepSemantics defaultStepSemantics) {
            this.defaultStepSemantics = defaultStepSemantics;
            return this;
        }

        /**
         * Sets the retry strategy of every step in the execution that does not set its own, including steps in child
         * contexts, map and parallel items, and steps that the SDK creates, such as the submitter step of
         * {@code waitForCallback}. A step's own {@link software.amazon.lambda.durable.config.StepConfig} retry strategy
         * wins. If not set, defaults to {@link RetryStrategies.Presets#DEFAULT}.
         *
         * @param defaultRetryStrategy the retry strategy for steps that do not set their own
         * @return This builder
         */
        public Builder withDefaultRetryStrategy(RetryStrategy defaultRetryStrategy) {
            this.defaultRetryStrategy = defaultRetryStrategy;
            return this;
        }

        /**
         * Registers one or more plugin factories for lifecycle event instrumentation.
         *
         * <p>Each factory is called once per Lambda invocation, with that invocation's {@code InvocationInfo}, and the
         * instance it returns receives only that invocation's hooks. Plugin instances can therefore keep per-invocation
         * state in plain fields even when the execution environment runs several executions concurrently.
         *
         * <p>Plugins receive hooks at invocation, operation, and user function boundaries. Non-fatal factory/hook
         * failures and null factory results are logged and skipped. {@link VirtualMachineError} and {@link ThreadDeath}
         * propagate, including when wrapped by asynchronous completion/future exceptions.
         *
         * <p>Calling this method replaces any previously registered factories. Hooks use registration order, except
         * invocation end, which uses reverse order under the same-thread lifecycle contract. A fresh builder combines
         * this explicit list with environment-selected factories. On a builder returned by
         * {@link DurableConfig#toBuilder()}, this method replaces the complete resolved list and dynamic discovery
         * remains disabled, including when the replacement list is empty.
         *
         * @param pluginFactories the plugin factories to register
         * @return This builder
         * @throws NullPointerException if any factory is null
         */
        public Builder withPlugins(DurableExecutionPluginFactory... pluginFactories) {
            Objects.requireNonNull(pluginFactories, "Plugins array cannot be null");
            var newFactories = new ArrayList<DurableExecutionPluginFactory>(pluginFactories.length);
            for (var pluginFactory : pluginFactories) {
                newFactories.add(Objects.requireNonNull(pluginFactory, "Plugin cannot be null"));
            }
            this.pluginFactories = newFactories;
            return this;
        }

        /**
         * Builds the DurableConfig instance.
         *
         * @return Immutable DurableConfig instance
         */
        public DurableConfig build() {
            return new DurableConfig(this);
        }
    }
}
