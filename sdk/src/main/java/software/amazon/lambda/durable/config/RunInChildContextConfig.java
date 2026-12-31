// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.config;

import java.util.Objects;
import software.amazon.lambda.durable.serde.SerDes;
import software.amazon.lambda.durable.util.ParameterValidator;

/**
 * Configuration options for RunInChildContext operations in durable executions.
 *
 * <p>This class provides a builder pattern for configuring various aspects of RunInChildContext execution.
 */
public class RunInChildContextConfig {
    private final SerDes serDes;
    private final Boolean isVirtual;
    private final String subType;

    private RunInChildContextConfig(Builder builder) {
        this.serDes = builder.serDes;
        this.isVirtual = Objects.requireNonNullElse(builder.isVirtual, false);
        this.subType = builder.subType;
    }

    /**
     * Returns the custom serializer for this RunInChildContext operation, or null if not specified (uses default
     * SerDes).
     */
    public SerDes serDes() {
        return serDes;
    }

    /** Returns true if the context operation will not be checkpointed, false otherwise. */
    public Boolean isVirtual() {
        return isVirtual;
    }

    /**
     * Returns the custom subtype recorded for this child context, or null if not specified (uses
     * {@code RunInChildContext}).
     */
    public String subType() {
        return subType;
    }

    public Builder toBuilder() {
        return new Builder().serDes(serDes).isVirtual(isVirtual).subType(subType);
    }

    /**
     * Creates a new builder for RunInChildContextConfig.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Builder for creating StepConfig instances. */
    public static class Builder {
        private SerDes serDes;
        private Boolean isVirtual;
        private String subType;

        private Builder() {}

        /**
         * Sets a custom serializer for the step.
         *
         * <p>If not specified, the RunInChildContext operation will use the default SerDes configured for the handler.
         * This allows per-operation customization of serialization behavior, useful for operations that need special
         * handling (e.g., custom date formats, encryption, compression).
         *
         * @param serDes the custom serializer to use, or null to use the default
         * @return this builder for method chaining
         */
        public Builder serDes(SerDes serDes) {
            this.serDes = serDes;
            return this;
        }

        /**
         * Sets whether the context is virtual (not checkpointed) or not.
         *
         * @param isVirtual true if the context is virtual (no checkpointing), false otherwise
         * @return this builder for method chaining
         */
        public Builder isVirtual(Boolean isVirtual) {
            this.isVirtual = isVirtual;
            return this;
        }

        /**
         * Sets the subtype recorded for the child context in execution history and passed to plugins.
         *
         * <p>Replay compares the subtype with the checkpoint, so changing it is a breaking change for executions that
         * are already in progress.
         *
         * @param subType 1 to 32 characters from {@code [a-zA-Z0-9-_]}, or null or empty to use
         *     {@code RunInChildContext}
         * @return this builder for method chaining
         * @throws IllegalArgumentException if the subtype is not supported
         */
        public Builder subType(String subType) {
            ParameterValidator.validateSubType(subType);
            this.subType = subType;
            return this;
        }

        /**
         * Builds the RunInChildContextConfig instance.
         *
         * @return a new StepConfig with the configured options
         */
        public RunInChildContextConfig build() {
            return new RunInChildContextConfig(this);
        }
    }
}
