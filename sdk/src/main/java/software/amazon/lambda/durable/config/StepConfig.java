// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.config;

import software.amazon.lambda.durable.retry.RetryStrategies;
import software.amazon.lambda.durable.retry.RetryStrategy;
import software.amazon.lambda.durable.serde.SerDes;
import software.amazon.lambda.durable.util.ParameterValidator;

/**
 * Configuration options for step operations in durable executions.
 *
 * <p>This class provides a builder pattern for configuring various aspects of step execution, including retry behavior
 * and delivery semantics.
 */
public class StepConfig {
    private final RetryStrategy retryStrategy;
    private final StepSemantics semanticsPerRetry;
    private final SerDes serDes;
    private final String subType;

    private StepConfig(Builder builder) {
        this.retryStrategy = builder.retryStrategy;
        this.semanticsPerRetry = builder.semanticsPerRetry;
        this.serDes = builder.serDes;
        this.subType = builder.subType;
    }

    /** Returns the retry strategy for this step, or the default strategy if not specified. */
    public RetryStrategy retryStrategy() {
        return retryStrategyOrDefault(RetryStrategies.Presets.DEFAULT);
    }

    /**
     * Returns the retry strategy for this step, or the given default if not specified.
     *
     * @param defaultRetryStrategy the strategy to return when this step does not specify any
     * @return the retry strategy of this step
     */
    public RetryStrategy retryStrategyOrDefault(RetryStrategy defaultRetryStrategy) {
        return retryStrategy != null ? retryStrategy : defaultRetryStrategy;
    }

    /**
     * Returns the delivery semantics per retry for this step, or {@link StepSemantics#AT_LEAST_ONCE} if not specified.
     * A step that does not specify semantics uses {@code DurableConfig.getDefaultStepSemantics()}.
     */
    public StepSemantics semanticsPerRetry() {
        return semanticsPerRetryOrDefault(StepSemantics.AT_LEAST_ONCE);
    }

    /**
     * Returns the delivery semantics per retry for this step, or the given default if not specified.
     *
     * @param defaultSemantics the semantics to return when this step does not specify any
     * @return the semantics of this step
     */
    public StepSemantics semanticsPerRetryOrDefault(StepSemantics defaultSemantics) {
        return semanticsPerRetry != null ? semanticsPerRetry : defaultSemantics;
    }

    /** Returns the custom serializer for this step, or null if not specified (uses default SerDes). */
    public SerDes serDes() {
        return serDes;
    }

    /** Returns the custom subtype recorded for this step, or null if not specified (uses {@code Step}). */
    public String subType() {
        return subType;
    }

    public Builder toBuilder() {
        return new Builder(retryStrategy, semanticsPerRetry, serDes).subType(subType);
    }

    /**
     * Creates a new builder for StepConfig.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder(null, null, null);
    }

    /** Builder for creating StepConfig instances. */
    public static class Builder {
        private RetryStrategy retryStrategy;
        private StepSemantics semanticsPerRetry;
        private SerDes serDes;
        private String subType;

        public Builder(RetryStrategy retryStrategy, StepSemantics semanticsPerRetry, SerDes serDes) {
            this.retryStrategy = retryStrategy;
            this.semanticsPerRetry = semanticsPerRetry;
            this.serDes = serDes;
        }

        /**
         * Sets the retry strategy for the step.
         *
         * @param retryStrategy the retry strategy to use, or null for default behavior
         * @return this builder for method chaining
         */
        public Builder retryStrategy(RetryStrategy retryStrategy) {
            this.retryStrategy = retryStrategy;
            return this;
        }

        /**
         * Sets the delivery semantics per retry for the step.
         *
         * @param semanticsPerRetry the delivery semantics to use
         * @return this builder for method chaining
         */
        public Builder semanticsPerRetry(StepSemantics semanticsPerRetry) {
            this.semanticsPerRetry = semanticsPerRetry;
            return this;
        }

        /**
         * Sets a custom serializer for the step.
         *
         * <p>If not specified, the step will use the default SerDes configured for the handler. This allows per-step
         * customization of serialization behavior, useful for steps that need special handling (e.g., custom date
         * formats, encryption, compression).
         *
         * @param serDes the custom serializer to use, or null to use the default
         * @return this builder for method chaining
         */
        public Builder serDes(SerDes serDes) {
            this.serDes = serDes;
            return this;
        }

        /**
         * Sets the subtype recorded for the step in execution history and passed to plugins.
         *
         * <p>Replay compares the subtype with the checkpoint, so changing it is a breaking change for executions that
         * are already in progress.
         *
         * @param subType 1 to 32 characters from {@code [a-zA-Z0-9-_]}, or null or empty to use {@code Step}
         * @return this builder for method chaining
         * @throws IllegalArgumentException if the subtype is not supported
         */
        public Builder subType(String subType) {
            ParameterValidator.validateSubType(subType);
            this.subType = subType;
            return this;
        }

        /**
         * Builds the StepConfig instance.
         *
         * @return a new StepConfig with the configured options
         */
        public StepConfig build() {
            return new StepConfig(this);
        }
    }
}
