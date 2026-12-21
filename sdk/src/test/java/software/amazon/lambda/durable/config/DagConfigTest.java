// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import software.amazon.lambda.durable.context.TriggerRule;

class DagConfigTest {

    @Test
    void defaultBuilder_usesSpecDefaults() {
        var config = DagConfig.builder().build();

        assertEquals(40, config.maxConcurrency());
        assertEquals(TriggerRule.ALL_SUCCESS, config.defaultTriggerRule());
        assertEquals(NestingType.NESTED, config.nesting());
        assertNull(config.completionConfig().minSuccessful());
        assertNull(config.completionConfig().toleratedFailureCount());
        assertNull(config.completionConfig().toleratedFailurePercentage());
    }

    @Test
    void builderWithCustomValues() {
        var completion = CompletionConfig.allSuccessful();

        var config = DagConfig.builder()
                .maxConcurrency(5)
                .completionConfig(completion)
                .defaultTriggerRule(TriggerRule.ALL_SUCCESS)
                .nesting(NestingType.FLAT)
                .build();

        assertEquals(5, config.maxConcurrency());
        assertSame(completion, config.completionConfig());
        assertEquals(TriggerRule.ALL_SUCCESS, config.defaultTriggerRule());
        assertEquals(NestingType.FLAT, config.nesting());
    }

    @Test
    void builderWithNullValues_usesDefaults() {
        var config = DagConfig.builder()
                .maxConcurrency(null)
                .completionConfig(null)
                .defaultTriggerRule(null)
                .nesting(null)
                .build();

        assertEquals(40, config.maxConcurrency());
        assertEquals(TriggerRule.ALL_SUCCESS, config.defaultTriggerRule());
        assertEquals(NestingType.NESTED, config.nesting());
    }

    @Test
    void builderRejectsMaxConcurrencyBelowOne() {
        assertThrows(IllegalArgumentException.class, () -> DagConfig.builder().maxConcurrency(0));
        assertThrows(IllegalArgumentException.class, () -> DagConfig.builder().maxConcurrency(-1));
    }

    @Test
    void toBuilder_preservesValues() {
        var config = DagConfig.builder()
                .maxConcurrency(5)
                .completionConfig(CompletionConfig.allSuccessful())
                .nesting(NestingType.FLAT)
                .build();

        var copy = config.toBuilder().build();

        assertEquals(5, copy.maxConcurrency());
        assertSame(config.completionConfig(), copy.completionConfig());
        assertEquals(NestingType.FLAT, copy.nesting());
    }
}
