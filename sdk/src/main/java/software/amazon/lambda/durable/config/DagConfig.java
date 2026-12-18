// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.config;

import java.util.Objects;
import software.amazon.lambda.durable.annotations.Experimental;
import software.amazon.lambda.durable.context.TriggerRule;

/**
 * Configuration for a DAG.
 *
 * <p>The configuration sets the concurrency limit, the early-completion rules, the default trigger rule, and the
 * default nesting of map and parallel tasks.
 */
@Experimental
public class DagConfig {
    private static final int DEFAULT_MAX_CONCURRENCY = 40;

    private final Integer maxConcurrency;
    private final CompletionConfig completionConfig;
    private final TriggerRule defaultTriggerRule;
    private final NestingType nesting;

    private DagConfig(Builder builder) {
        this.maxConcurrency = Objects.requireNonNullElse(builder.maxConcurrency, DEFAULT_MAX_CONCURRENCY);
        this.completionConfig = Objects.requireNonNullElse(builder.completionConfig, CompletionConfig.allCompleted());
        this.defaultTriggerRule = Objects.requireNonNullElse(builder.defaultTriggerRule, TriggerRule.ALL_SUCCESS);
        this.nesting = Objects.requireNonNullElse(builder.nesting, NestingType.NESTED);
    }

    /** Returns the maximum number of task operations running at once. Defaults to 40. */
    @Experimental
    public Integer maxConcurrency() {
        return maxConcurrency;
    }

    /** Returns the early-completion rules. Defaults to draining all tasks. */
    @Experimental
    public CompletionConfig completionConfig() {
        return completionConfig;
    }

    /** Returns the trigger rule for tasks that have no explicit rule. Defaults to {@code ALL_SUCCESS}. */
    @Experimental
    public TriggerRule defaultTriggerRule() {
        return defaultTriggerRule;
    }

    /** Returns the default nesting for map and parallel tasks. Defaults to {@link NestingType#NESTED}. */
    @Experimental
    public NestingType nesting() {
        return nesting;
    }

    /** Returns a builder initialized with this configuration. */
    @Experimental
    public Builder toBuilder() {
        return new Builder()
                .maxConcurrency(maxConcurrency)
                .completionConfig(completionConfig)
                .defaultTriggerRule(defaultTriggerRule)
                .nesting(nesting);
    }

    /** Creates a builder for {@link DagConfig}. */
    @Experimental
    public static Builder builder() {
        return new Builder();
    }

    /** Builder for {@link DagConfig}. */
    @Experimental
    public static class Builder {
        private Integer maxConcurrency;
        private CompletionConfig completionConfig;
        private TriggerRule defaultTriggerRule;
        private NestingType nesting;

        private Builder() {}

        /**
         * Sets the maximum number of task operations running at once.
         *
         * @param maxConcurrency the concurrency limit, or null for the default of 40
         * @return this builder
         */
        @Experimental
        public Builder maxConcurrency(Integer maxConcurrency) {
            if (maxConcurrency != null && maxConcurrency < 1) {
                throw new IllegalArgumentException("maxConcurrency must be at least 1, got: " + maxConcurrency);
            }
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        /**
         * Sets the early-completion rules.
         *
         * @param completionConfig the completion rules, or null for the default of draining all tasks
         * @return this builder
         */
        @Experimental
        public Builder completionConfig(CompletionConfig completionConfig) {
            this.completionConfig = completionConfig;
            return this;
        }

        /**
         * Sets the trigger rule for tasks that have no explicit rule.
         *
         * @param defaultTriggerRule the default trigger rule, or null for {@code ALL_SUCCESS}
         * @return this builder
         */
        @Experimental
        public Builder defaultTriggerRule(TriggerRule defaultTriggerRule) {
            this.defaultTriggerRule = defaultTriggerRule;
            return this;
        }

        /**
         * Sets the default nesting for map and parallel tasks.
         *
         * @param nesting the nesting type, or null for {@link NestingType#NESTED}
         * @return this builder
         */
        @Experimental
        public Builder nesting(NestingType nesting) {
            this.nesting = nesting;
            return this;
        }

        /** Builds the configuration. */
        @Experimental
        public DagConfig build() {
            return new DagConfig(this);
        }
    }
}
