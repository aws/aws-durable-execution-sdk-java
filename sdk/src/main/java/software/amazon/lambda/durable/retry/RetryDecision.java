// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.retry;

import java.time.Duration;
import software.amazon.lambda.durable.annotations.Experimental;

/** Represents a decision about whether to retry a failed operation, how long to wait, and whether to pause. */
public class RetryDecision {
    private final boolean shouldRetry;
    private final Duration delay;
    private final boolean pause;

    private RetryDecision(boolean shouldRetry, Duration delay, boolean pause) {
        this.shouldRetry = shouldRetry;
        this.delay = delay != null ? delay : Duration.ZERO;
        this.pause = pause;
    }

    /**
     * Creates a retry decision indicating the operation should be retried after the specified delay.
     *
     * @param delay the duration to wait before retrying
     * @return a RetryDecision indicating retry with the specified delay
     */
    public static RetryDecision retry(Duration delay) {
        return retry(delay, false);
    }

    /**
     * Creates a retry decision that also pauses the durable execution after the failed attempt.
     *
     * <p>The step saves its RETRY checkpoint, asks Lambda to pause the execution, and ends the invocation. After a
     * {@code ResumeDurableExecution} call, the step runs its next attempt. Pausing never changes the number of
     * attempts.
     *
     * <p>Only a step pauses. The submitter step of {@code waitForCallback} pauses too. {@code withRetry} ignores the
     * pause and waits as usual.
     *
     * <p>The invocation waits for steps that are still running in other parallel or map branches. Their code can keep
     * running, but the SDK does not save a result produced after the pause. After the resume, an at-least-once step
     * runs again, and an at-most-once step counts the attempt as interrupted.
     *
     * <p>The function's execution role needs {@code lambda:PauseDurableExecution} on the function's durable execution
     * ARNs, and {@code kms:Decrypt} when a customer managed key protects the execution. If the pause call fails, the
     * SDK logs a warning and the step retries as usual.
     *
     * @param delay the duration to wait before retrying after the execution is resumed
     * @param pause whether to pause the execution after this failed attempt
     * @return a RetryDecision indicating retry with the specified delay and pause choice
     * @apiNote <b>Experimental.</b> This API is experimental and may be changed or removed in future releases without a
     *     major-version bump.
     */
    @Experimental
    public static RetryDecision retry(Duration delay, boolean pause) {
        return new RetryDecision(true, delay, pause);
    }

    /**
     * Creates a retry decision indicating the operation should not be retried.
     *
     * @return a RetryDecision indicating no retry should be attempted
     */
    public static RetryDecision fail() {
        return new RetryDecision(false, Duration.ZERO, false);
    }

    /** @return true if the operation should be retried, false otherwise */
    public boolean shouldRetry() {
        return shouldRetry;
    }

    /** @return the duration to wait before retrying, or Duration.ZERO if no retry */
    public Duration delay() {
        return delay;
    }

    /**
     * Returns whether the execution pauses after this failed attempt.
     *
     * <p>Only meaningful when {@link #shouldRetry()} is true.
     *
     * @return true if the step pauses the execution after it saves the RETRY checkpoint
     * @apiNote <b>Experimental.</b> This API is experimental and may be changed or removed in future releases without a
     *     major-version bump.
     */
    @Experimental
    public boolean shouldPause() {
        return pause;
    }

    @Override
    public String toString() {
        if (!shouldRetry) {
            return "RetryDecision{fail}";
        }
        return pause
                ? String.format("RetryDecision{retry after %s, pause}", delay)
                : String.format("RetryDecision{retry after %s}", delay);
    }
}
