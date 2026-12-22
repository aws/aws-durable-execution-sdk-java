// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class DagConfigTest {

    @Test
    void defaultBuilder_usesSpecDefaults() {
        var config = DagConfig.builder().build();

        assertEquals(40, config.maxConcurrency());
        assertEquals(NestingType.NESTED, config.nesting());
    }

    @Test
    void builderWithCustomValues() {
        var config =
                DagConfig.builder().maxConcurrency(5).nesting(NestingType.FLAT).build();

        assertEquals(5, config.maxConcurrency());
        assertEquals(NestingType.FLAT, config.nesting());
    }

    @Test
    void builderWithNullValues_usesDefaults() {
        var config = DagConfig.builder().maxConcurrency(null).nesting(null).build();

        assertEquals(40, config.maxConcurrency());
        assertEquals(NestingType.NESTED, config.nesting());
    }

    @Test
    void builderRejectsMaxConcurrencyBelowOne() {
        assertThrows(IllegalArgumentException.class, () -> DagConfig.builder().maxConcurrency(0));
        assertThrows(IllegalArgumentException.class, () -> DagConfig.builder().maxConcurrency(-1));
    }

    @Test
    void toBuilder_preservesValues() {
        var config =
                DagConfig.builder().maxConcurrency(5).nesting(NestingType.FLAT).build();

        var copy = config.toBuilder().build();

        assertEquals(5, copy.maxConcurrency());
        assertEquals(NestingType.FLAT, copy.nesting());
    }
}
