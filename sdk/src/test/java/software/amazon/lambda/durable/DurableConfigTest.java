// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.lambda.durable.client.DurableExecutionClient;
import software.amazon.lambda.durable.client.LambdaDurableFunctionsClient;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.plugin.DurableExecutionPlugin;
import software.amazon.lambda.durable.plugin.DurableExecutionPluginFactory;
import software.amazon.lambda.durable.plugin.InvocationInfo;
import software.amazon.lambda.durable.plugin.PluginRunner;
import software.amazon.lambda.durable.retry.JitterStrategy;
import software.amazon.lambda.durable.retry.PollingStrategies;
import software.amazon.lambda.durable.retry.RetryStrategies;
import software.amazon.lambda.durable.serde.JacksonSerDes;
import software.amazon.lambda.durable.serde.SerDes;

class DurableConfigTest {

    private DurableExecutionClient mockClient;
    private SerDes mockSerDes;
    private ExecutorService mockExecutor;

    @BeforeEach
    void setUp() {
        mockClient = mock(DurableExecutionClient.class);
        mockSerDes = mock(SerDes.class);
        mockExecutor = mock(ExecutorService.class);
    }

    @Test
    void testDefaultConfig_CreatesWithDefaults() {
        var config = DurableConfig.defaultConfig();

        assertNotNull(config);
        assertNotNull(config.getDurableExecutionClient());
        assertInstanceOf(LambdaDurableFunctionsClient.class, config.getDurableExecutionClient());
        assertNotNull(config.getSerDes());
        assertInstanceOf(JacksonSerDes.class, config.getSerDes());
        assertNotNull(config.getExecutorService());
        assertInstanceOf(ExecutorService.class, config.getExecutorService());
    }

    @Test
    void testBuilder_WithCustomDurableExecutionClient() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        assertNotNull(config);
        assertEquals(mockClient, config.getDurableExecutionClient());
        assertNotNull(config.getSerDes());
        assertInstanceOf(JacksonSerDes.class, config.getSerDes());
        assertNotNull(config.getExecutorService());
        assertInstanceOf(ExecutorService.class, config.getExecutorService());
    }

    @Test
    void testBuilder_WithCustomSerDes() {
        var config = DurableConfig.builder().withSerDes(mockSerDes).build();

        assertNotNull(config);
        assertNotNull(config.getDurableExecutionClient());
        assertEquals(mockSerDes, config.getSerDes());
        assertNotNull(config.getExecutorService());
    }

    @Test
    void testBuilder_WithCustomExecutorService() {
        var config = DurableConfig.builder().withExecutorService(mockExecutor).build();

        assertNotNull(config);
        assertEquals(mockExecutor, config.getExecutorService());
        assertNotNull(config.getDurableExecutionClient());
        assertNotNull(config.getSerDes());
    }

    @Test
    void testBuilder_DeserializeAfterSerializationDefaultsToTrue() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        assertTrue(config.shouldDeserializeAfterSerialization());
    }

    @Test
    void testBuilder_WithDeserializeAfterSerializationDisabled() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withDeserializeAfterSerialization(false)
                .build();

        assertFalse(config.shouldDeserializeAfterSerialization());
    }

    @Test
    void testBuilder_DefaultStepSemanticsDefaultsToAtLeastOnce() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        assertEquals(StepSemantics.AT_LEAST_ONCE, config.getDefaultStepSemantics());
    }

    @Test
    void testToBuilder_KeepsDefaultStepSemantics() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withDefaultStepSemantics(StepSemantics.AT_LEAST_ONCE_ASYNC)
                .build();

        assertEquals(
                StepSemantics.AT_LEAST_ONCE_ASYNC, config.toBuilder().build().getDefaultStepSemantics());
    }

    @Test
    void testBuilder_DefaultRetryStrategyDefaultsToSdkDefault() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        assertSame(RetryStrategies.Presets.DEFAULT, config.getDefaultRetryStrategy());
    }

    @Test
    void testBuilder_WithDefaultRetryStrategy() {
        var strategy = RetryStrategies.Presets.NO_RETRY;
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withDefaultRetryStrategy(strategy)
                .build();

        assertSame(strategy, config.getDefaultRetryStrategy());
    }

    @Test
    void testToBuilder_KeepsDefaultRetryStrategy() {
        var strategy = RetryStrategies.Presets.NO_RETRY;
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withDefaultRetryStrategy(strategy)
                .build();

        assertSame(strategy, config.toBuilder().build().getDefaultRetryStrategy());
    }

    @Test
    void testBuilder_NullDefaultRetryStrategyUsesSdkDefault() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withDefaultRetryStrategy(null)
                .build();

        assertSame(RetryStrategies.Presets.DEFAULT, config.getDefaultRetryStrategy());
    }

    // Temporary: remove along with the checkpointEmptyMap flag in a future major version.
    @Test
    void testBuilder_CheckpointEmptyMapDefaultsToFalse() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        assertFalse(config.shouldCheckpointEmptyMap());
    }

    // Temporary: remove along with the checkpointEmptyMap flag in a future major version.
    @Test
    void testBuilder_WithCheckpointEmptyMapEnabled() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withCheckpointEmptyMap(true)
                .build();

        assertTrue(config.shouldCheckpointEmptyMap());
    }

    @Test
    void testBuilder_WithAllCustomComponents() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withSerDes(mockSerDes)
                .withExecutorService(mockExecutor)
                .build();

        assertNotNull(config);
        assertEquals(mockClient, config.getDurableExecutionClient());
        assertEquals(mockSerDes, config.getSerDes());
        assertEquals(mockExecutor, config.getExecutorService());
    }

    @Test
    void testBuilder_NullDurableExecutionClient_ThrowsException() {
        var builder = DurableConfig.builder();

        var exception = assertThrows(NullPointerException.class, () -> {
            builder.withDurableExecutionClient(null);
        });

        assertEquals("DurableExecutionClient cannot be null", exception.getMessage());
    }

    @Test
    void testBuilder_NullSerDes_ThrowsException() {
        var builder = DurableConfig.builder();

        var exception = assertThrows(NullPointerException.class, () -> {
            builder.withSerDes(null);
        });

        assertEquals("SerDes cannot be null", exception.getMessage());
    }

    @Test
    void testBuilder_FluentAPI() {
        var builder = DurableConfig.builder();

        // Verify fluent API returns builder
        assertSame(builder, builder.withDurableExecutionClient(mockClient));
        assertSame(builder, builder.withSerDes(mockSerDes));
        assertSame(builder, builder.withExecutorService(mockExecutor));
        assertSame(builder, builder.withDeserializeAfterSerialization(false));
    }

    @Test
    void testBuilder_Immutability() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withSerDes(mockSerDes)
                .build();

        // Verify config is immutable (no setters available)
        assertNotNull(config.getDurableExecutionClient());
        assertNotNull(config.getSerDes());

        // Build another config from same builder should create new instance
        var config2 = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withSerDes(mockSerDes)
                .build();

        assertNotSame(config, config2);
    }

    @Test
    void testDefaultDurableExecutionClient_UsesDefaultRegion() {
        // Test that default client creation works with default region fallback
        var config = DurableConfig.defaultConfig();
        var client = config.getDurableExecutionClient();

        assertNotNull(client);
        assertInstanceOf(LambdaDurableFunctionsClient.class, client);
    }

    @Test
    void testDefaultSerDes_IsJacksonSerDes() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        var serDes = config.getSerDes();
        assertInstanceOf(JacksonSerDes.class, serDes);
    }

    @Test
    void testDefaultExecutorService_IsNotNull() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        var executor = config.getExecutorService();
        assertNotNull(executor);
        assertFalse(executor.isShutdown());
    }

    @Test
    void testBuilder_MultipleBuilds_CreateIndependentInstances() {
        var builder = DurableConfig.builder().withDurableExecutionClient(mockClient);

        var config1 = builder.build();
        var config2 = builder.build();

        assertNotSame(config1, config2);
        assertEquals(config1.getDurableExecutionClient(), config2.getDurableExecutionClient());

        // ExecutorService should be different instances (each gets its own)
        assertSame(config1.getExecutorService(), config2.getExecutorService());
    }

    @Test
    void testBuilder_NullExecutorService_AllowedAndUsesDefault() {
        // ExecutorService can be null - DurableConfig will create default
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withExecutorService(null)
                .build();

        assertNotNull(config.getExecutorService());
    }

    @Test
    void testDefaultConfig_CreatesNewInstancesEachTime() {
        var config1 = DurableConfig.defaultConfig();
        var config2 = DurableConfig.defaultConfig();

        assertNotSame(config1, config2);
        assertSame(config1.getExecutorService(), config2.getExecutorService());
    }

    @Test
    void testBuilder_EmptyBuild_UsesAllDefaults() {
        var config = DurableConfig.builder().build();

        assertNotNull(config);
        assertNotNull(config.getDurableExecutionClient());
        assertInstanceOf(LambdaDurableFunctionsClient.class, config.getDurableExecutionClient());
        assertNotNull(config.getSerDes());
        assertInstanceOf(JacksonSerDes.class, config.getSerDes());
        assertNotNull(config.getExecutorService());
    }

    @Test
    void testBuilder_PartialConfiguration_FillsDefaults() {
        var config = DurableConfig.builder().withSerDes(mockSerDes).build();

        assertNotNull(config);
        // Custom SerDes
        assertEquals(mockSerDes, config.getSerDes());
        // Default client and executor
        assertNotNull(config.getDurableExecutionClient());
        assertInstanceOf(LambdaDurableFunctionsClient.class, config.getDurableExecutionClient());
        assertNotNull(config.getExecutorService());
    }

    @Test
    void testBuilder_WithLambdaClientBuilder_CreatesLambdaDurableFunctionsClient() {
        var lambdaClientBuilder = LambdaClient.builder()
                .region(software.amazon.awssdk.regions.Region.US_WEST_2)
                .credentialsProvider(software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                        software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create("test", "test")));

        var config = DurableConfig.builder()
                .withLambdaClientBuilder(lambdaClientBuilder)
                .build();

        assertNotNull(config.getDurableExecutionClient());
        assertInstanceOf(LambdaDurableFunctionsClient.class, config.getDurableExecutionClient());
    }

    @Test
    void testBuilder_WithLambdaClientBuilder_NullThrowsException() {
        var builder = DurableConfig.builder();

        var exception = assertThrows(NullPointerException.class, () -> builder.withLambdaClientBuilder(null));

        assertEquals("LambdaClient cannot be null", exception.getMessage());
    }

    @Test
    void testAddUserAgentSuffix_SetsUserAgentOnBuilder() {
        var lambdaClientBuilder = LambdaClient.builder();

        var result = DurableConfig.addUserAgentSuffix(lambdaClientBuilder);

        var overrideConfig = result.overrideConfiguration();
        var userAgentSuffix = overrideConfig.advancedOption(SdkAdvancedClientOption.USER_AGENT_SUFFIX);
        assertTrue(userAgentSuffix.isPresent(), "USER_AGENT_SUFFIX should be set");
        assertTrue(
                userAgentSuffix.get().contains("aws-durable-execution-sdk-java/"),
                "User agent suffix should contain SDK identifier, got: " + userAgentSuffix.get());
    }

    @Test
    void testAddUserAgentSuffix_PreservesExistingConfiguration() {
        var lambdaClientBuilder =
                LambdaClient.builder().overrideConfiguration(c -> c.putHeader("X-Custom-Header", "test-value"));

        var result = DurableConfig.addUserAgentSuffix(lambdaClientBuilder);

        var overrideConfig = result.overrideConfiguration();
        var userAgentSuffix = overrideConfig.advancedOption(SdkAdvancedClientOption.USER_AGENT_SUFFIX);
        assertTrue(userAgentSuffix.isPresent());
        assertTrue(userAgentSuffix.get().contains("aws-durable-execution-sdk-java/"));
    }

    @Test
    void testAddUserAgentSuffix_ReturnsSameBuilderInstance() {
        var lambdaClientBuilder = LambdaClient.builder();

        var result = DurableConfig.addUserAgentSuffix(lambdaClientBuilder);

        assertSame(lambdaClientBuilder, result);
    }

    // --- Polling strategy tests ---

    @Test
    void testDefaultConfig_PollingStrategyDefaults() {
        var config = DurableConfig.defaultConfig();

        assertNotNull(config.getPollingStrategy());
        assertSame(PollingStrategies.Presets.DEFAULT, config.getPollingStrategy());
        assertEquals(Duration.ofSeconds(0), config.getCheckpointDelay());
    }

    @Test
    void testBuilder_WithCustomPollingStrategy() {
        var customStrategy = PollingStrategies.exponentialBackoff(
                Duration.ofMillis(500), 3.0, JitterStrategy.NONE, Duration.ofSeconds(10));
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPollingStrategy(customStrategy)
                .build();

        assertSame(customStrategy, config.getPollingStrategy());
    }

    @Test
    void testBuilder_WithFixedDelayPollingStrategy() {
        var fixedStrategy = PollingStrategies.fixedDelay(Duration.ofMillis(200));
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPollingStrategy(fixedStrategy)
                .build();

        assertSame(fixedStrategy, config.getPollingStrategy());
    }

    @Test
    void testBuilder_WithPollingStrategyNull_UsesDefault() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPollingStrategy(null)
                .build();

        assertSame(PollingStrategies.Presets.DEFAULT, config.getPollingStrategy());
    }

    @Test
    void testBuilder_WithCustomCheckpointDelay() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withCheckpointDelay(Duration.ofSeconds(5))
                .build();

        assertEquals(Duration.ofSeconds(5), config.getCheckpointDelay());
    }

    @Test
    void testBuilder_WithPollingStrategyAndCheckpointDelay() {
        var customStrategy = PollingStrategies.exponentialBackoff(
                Duration.ofMillis(200), 1.5, JitterStrategy.HALF, Duration.ofSeconds(10));
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPollingStrategy(customStrategy)
                .withCheckpointDelay(Duration.ofSeconds(2))
                .build();

        assertSame(customStrategy, config.getPollingStrategy());
        assertEquals(Duration.ofSeconds(2), config.getCheckpointDelay());
    }

    @Test
    void testBuilder_FluentAPI_PollingMethods() {
        var builder = DurableConfig.builder();
        var strategy = PollingStrategies.Presets.DEFAULT;

        assertSame(builder, builder.withPollingStrategy(strategy));
        assertSame(builder, builder.withCheckpointDelay(Duration.ofSeconds(1)));
    }

    @Test
    void testBuilder_CheckpointDelayNull_UsesDefault() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withCheckpointDelay(null)
                .build();

        assertEquals(Duration.ofSeconds(0), config.getCheckpointDelay());
    }

    // --- validateConfiguration tests ---

    @Test
    void validateConfiguration_PassesForValidConfig() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withSerDes(mockSerDes)
                .withExecutorService(mockExecutor)
                .build();

        // Should not throw — all fields are set
        config.validateConfiguration();
    }

    @Test
    void validateConfiguration_ThrowsWhenDurableExecutionClientIsNull() throws Exception {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        setField(config, "durableExecutionClient", null);

        var ex = assertThrows(IllegalStateException.class, config::validateConfiguration);
        assertEquals("DurableExecutionClient configuration failed", ex.getMessage());
    }

    @Test
    void validateConfiguration_ThrowsWhenSerDesIsNull() throws Exception {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        setField(config, "serDes", null);

        var ex = assertThrows(IllegalStateException.class, config::validateConfiguration);
        assertEquals("SerDes configuration failed", ex.getMessage());
    }

    @Test
    void validateConfiguration_ThrowsWhenExecutorServiceIsNull() throws Exception {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        setField(config, "executorService", null);

        var ex = assertThrows(IllegalStateException.class, config::validateConfiguration);
        assertEquals("ExecutorService configuration failed", ex.getMessage());
    }

    @Test
    void validateConfiguration_ChecksClientBeforeSerDes() throws Exception {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        setField(config, "durableExecutionClient", null);
        setField(config, "serDes", null);

        var ex = assertThrows(IllegalStateException.class, config::validateConfiguration);
        assertEquals("DurableExecutionClient configuration failed", ex.getMessage());
    }

    @Test
    void validateConfiguration_ChecksSerDesBeforeExecutorService() throws Exception {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        setField(config, "serDes", null);
        setField(config, "executorService", null);

        var ex = assertThrows(IllegalStateException.class, config::validateConfiguration);
        assertEquals("SerDes configuration failed", ex.getMessage());
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    // --- Plugin registration tests ---

    @Test
    void testDefaultConfig_NoPluginFactories() {
        var config = DurableConfig.defaultConfig();

        assertNotNull(config.getPluginFactories());
        assertTrue(config.getPluginFactories().isEmpty());
    }

    @Test
    void testBuilder_NoPlugins_NoPluginFactories() {
        var config =
                DurableConfig.builder().withDurableExecutionClient(mockClient).build();

        assertNotNull(config.getPluginFactories());
        assertTrue(config.getPluginFactories().isEmpty());
    }

    @Test
    void testBuilder_WithPlugin_RegistersFactory() {
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPlugins(info -> new DurableExecutionPlugin() {})
                .build();

        assertEquals(1, config.getPluginFactories().size());
    }

    @Test
    void testBuilder_WithMultiplePlugins_AllRegisteredInOrder() {
        var calls = new ArrayList<String>();
        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPlugins(info -> new TestPlugin("p1", calls), info -> new TestPlugin("p2", calls))
                .build();

        new PluginRunner(config.getPluginFactories()).onInvocationStart(invocationInfo());

        assertEquals(List.of("p1:onInvocationStart", "p2:onInvocationStart"), calls);
    }

    @Test
    void testBuilder_WithPlugins_CalledMultipleTimes_Replaces() {
        var calls = new ArrayList<String>();

        var config = DurableConfig.builder()
                .withDurableExecutionClient(mockClient)
                .withPlugins(info -> new TestPlugin("p1", calls))
                .withPlugins(info -> new TestPlugin("p2", calls), info -> new TestPlugin("p3", calls))
                .build();

        new PluginRunner(config.getPluginFactories()).onInvocationStart(invocationInfo());

        assertEquals(List.of("p2:onInvocationStart", "p3:onInvocationStart"), calls);
    }

    @Test
    void testBuilder_WithPlugins_NullArrayThrows() {
        var builder = DurableConfig.builder();

        var ex = assertThrows(
                NullPointerException.class, () -> builder.withPlugins((DurableExecutionPluginFactory[]) null));
        assertEquals("Plugins array cannot be null", ex.getMessage());
    }

    @Test
    void testBuilder_WithPlugins_NullElementThrows() {
        var builder = DurableConfig.builder();

        var ex = assertThrows(
                NullPointerException.class, () -> builder.withPlugins(new DurableExecutionPluginFactory[] {null}));
        assertEquals("Plugin cannot be null", ex.getMessage());
    }

    @Test
    void testBuilder_WithPlugins_FluentAPI() {
        var builder = DurableConfig.builder();

        assertSame(builder, builder.withPlugins(info -> new DurableExecutionPlugin() {}));
    }

    private static InvocationInfo invocationInfo() {
        return new InvocationInfo("req-1", "arn:test", true, Instant.now(), Map.of(), Map.of());
    }

    /** Simple test plugin that records hook calls. */
    private static class TestPlugin implements DurableExecutionPlugin {
        private final String name;
        private final List<String> calls;

        TestPlugin(String name, List<String> calls) {
            this.name = name;
            this.calls = calls;
        }

        @Override
        public void onInvocationStart(InvocationInfo info) {
            calls.add(name + ":onInvocationStart");
        }
    }
}
