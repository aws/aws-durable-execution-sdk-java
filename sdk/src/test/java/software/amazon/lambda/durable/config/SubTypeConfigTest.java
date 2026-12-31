// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.config;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SubTypeConfigTest {

    private static final String UNSUPPORTED = "not supported";

    @Test
    void stepConfigRejectsUnsupportedSubType() {
        var builder = StepConfig.builder();

        assertThrows(IllegalArgumentException.class, () -> builder.subType(UNSUPPORTED));
    }

    @Test
    void callbackConfigRejectsUnsupportedSubType() {
        var builder = CallbackConfig.builder();

        assertThrows(IllegalArgumentException.class, () -> builder.subType(UNSUPPORTED));
    }

    @Test
    void runInChildContextConfigRejectsUnsupportedSubType() {
        var builder = RunInChildContextConfig.builder();

        assertThrows(IllegalArgumentException.class, () -> builder.subType(UNSUPPORTED));
    }
}
