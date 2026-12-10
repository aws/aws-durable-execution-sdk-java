// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.examples.step;

import java.time.Duration;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.DurableContext;
import software.amazon.lambda.durable.DurableHandler;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.retry.RetryDecision;
import software.amazon.lambda.durable.retry.RetryStrategies;

/**
 * Example of a default retry strategy that makes retries opt-in.
 *
 * <p>The handler disables retries for every step. The first step fails without a retry. The second step sets its own
 * retry strategy, which wins over the default, and succeeds on its second attempt.
 */
public class DefaultRetryStrategyExample extends DurableHandler<Object, String> {

    @Override
    protected DurableConfig createConfiguration() {
        return DurableConfig.builder()
                .withDefaultRetryStrategy(RetryStrategies.Presets.NO_RETRY)
                .build();
    }

    @Override
    public String handleRequest(Object input, DurableContext context) {
        var defaultOutcome = "not-run";
        try {
            context.step("no-retry-by-default", String.class, stepCtx -> {
                throw new IllegalStateException("failed attempt " + stepCtx.getAttempt());
            });
        } catch (IllegalStateException e) {
            defaultOutcome = "failed-without-retry";
        }

        var attempts = context.step(
                "retry-override",
                Integer.class,
                stepCtx -> {
                    if (stepCtx.getAttempt() == 1) {
                        throw new IllegalStateException("try again");
                    }
                    return stepCtx.getAttempt();
                },
                StepConfig.builder()
                        .retryStrategy((error, attempt) ->
                                attempt < 2 ? RetryDecision.retry(Duration.ofSeconds(1)) : RetryDecision.fail())
                        .build());

        return defaultOutcome + ", attempts=" + attempts;
    }
}
