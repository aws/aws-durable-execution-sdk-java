// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.operation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.awssdk.services.lambda.model.OperationAction;
import software.amazon.awssdk.services.lambda.model.OperationStatus;
import software.amazon.awssdk.services.lambda.model.StepDetails;
import software.amazon.lambda.durable.DurableConfig;
import software.amazon.lambda.durable.TestUtils;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.client.DurableExecutionClient;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.config.StepSemantics;
import software.amazon.lambda.durable.context.DurableContextImpl;
import software.amazon.lambda.durable.execution.ExecutionManager;
import software.amazon.lambda.durable.execution.ThreadContext;
import software.amazon.lambda.durable.execution.ThreadType;
import software.amazon.lambda.durable.logging.DurableLogger;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.model.OperationSubType;
import software.amazon.lambda.durable.retry.RetryDecision;
import software.amazon.lambda.durable.serde.JacksonSerDes;

class StepOperationPauseTest {
    private static final String OPERATION_ID = "1";
    private static final String OPERATION_NAME = "test-step";
    private static final OperationIdentifier IDENTIFIER =
            OperationIdentifier.of(OPERATION_ID, OPERATION_NAME, OperationSubType.STEP);

    private final DurableExecutionClient client = mock(DurableExecutionClient.class);
    private final ExecutionManager executionManager = mock(ExecutionManager.class);
    private final DurableContextImpl durableContext = mock(DurableContextImpl.class);
    private final DurableLogger logger = mock(DurableLogger.class);
    private static final ExecutorService DIRECT_EXECUTOR = new AbstractExecutorService() {
        private final AtomicBoolean shutdown = new AtomicBoolean();

        @Override
        public void shutdown() {
            shutdown.set(true);
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown.set(true);
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown.get();
        }

        @Override
        public boolean isTerminated() {
            return shutdown.get();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    };

    @BeforeEach
    void setUp() {
        when(durableContext.getExecutionManager()).thenReturn(executionManager);
        when(durableContext.getExecutionArn()).thenReturn("arn");
        when(durableContext.getLogger()).thenReturn(logger);
        when(executionManager.getCurrentThreadContext()).thenReturn(new ThreadContext(OPERATION_ID, ThreadType.STEP));
        when(executionManager.sendOperationUpdate(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(durableContext.getDurableConfig())
                .thenReturn(DurableConfig.builder()
                        .withExecutorService(DIRECT_EXECUTOR)
                        .withDurableExecutionClient(client)
                        .build());
        TestUtils.executeOperationTasks(executionManager, durableContext);
    }

    private StepOperation<String> newStep(RetryDecision decision, StepSemantics semantics) {
        var config = StepConfig.builder()
                .serDes(new JacksonSerDes())
                .semanticsPerRetry(semantics)
                .retryStrategy((error, attempt) -> decision)
                .build();
        return new StepOperation<>(
                IDENTIFIER,
                stepContext -> {
                    throw new IllegalStateException("boom");
                },
                TypeToken.get(String.class),
                config,
                durableContext);
    }

    @Test
    void pauseIsRequestedAfterRetryCheckpointAndSuspendsTheInvocation() {
        doThrow(new RuntimeException("stop")).when(executionManager).suspendExecution();
        var operation = newStep(RetryDecision.retry(Duration.ofSeconds(5), true), StepSemantics.AT_LEAST_ONCE);

        operation.execute();

        var token = ArgumentCaptor.forClass(String.class);
        verify(client).pauseExecution(eq("arn"), token.capture(), contains("failed attempt 1"));
        assertTrue(token.getValue().matches("[0-9a-f]{64}"));
        verify(executionManager).suspendExecution();
        verify(executionManager, never()).pollForOperationUpdates(anyString(), any());
    }

    @Test
    void retryCheckpointIsSentBeforeThePauseAndThePauseBeforeSuspension() {
        doThrow(new RuntimeException("stop")).when(executionManager).suspendExecution();
        var operation = newStep(RetryDecision.retry(Duration.ofSeconds(5), true), StepSemantics.AT_LEAST_ONCE);

        operation.execute();

        var order = inOrder(executionManager, client);
        order.verify(executionManager).sendOperationUpdate(argThat(update -> update.action() == OperationAction.RETRY));
        order.verify(client).pauseExecution(anyString(), anyString(), anyString());
        order.verify(executionManager).suspendExecution();
    }

    @Test
    void pauseFailureLogsWarningAndRetriesAsUsual() {
        doThrow(new RuntimeException("denied")).when(client).pauseExecution(anyString(), anyString(), anyString());
        when(executionManager.pollForOperationUpdates(anyString(), any())).thenReturn(new CompletableFuture<>());
        var operation = newStep(RetryDecision.retry(Duration.ofSeconds(5), true), StepSemantics.AT_LEAST_ONCE);

        operation.execute();

        verify(client).pauseExecution(anyString(), anyString(), anyString());
        verify(logger).warn(contains("Could not pause"), eq(OPERATION_NAME), eq(1), any(RuntimeException.class));
        verify(executionManager, never()).suspendExecution();
        verify(executionManager).pollForOperationUpdates(anyString(), any());
    }

    @Test
    void interruptedAtMostOnceReplayDoesNotPause() {
        var existing = Operation.builder()
                .id(OPERATION_ID)
                .name(OPERATION_NAME)
                .status(OperationStatus.STARTED)
                .stepDetails(StepDetails.builder().attempt(1).build())
                .build();
        when(executionManager.getOperationAndUpdateReplayState(OPERATION_ID)).thenReturn(existing);
        when(executionManager.pollForOperationUpdates(anyString(), any())).thenReturn(new CompletableFuture<>());
        var operation = newStep(RetryDecision.retry(Duration.ofSeconds(5), true), StepSemantics.AT_MOST_ONCE);

        operation.execute();

        verify(client, never()).pauseExecution(anyString(), anyString(), anyString());
        verify(executionManager, never()).suspendExecution();
        verify(executionManager).pollForOperationUpdates(anyString(), any());
    }

    @Test
    void decisionWithoutPauseKeepsNormalRetry() {
        when(executionManager.pollForOperationUpdates(anyString(), any())).thenReturn(new CompletableFuture<>());
        var operation = newStep(RetryDecision.retry(Duration.ofSeconds(5)), StepSemantics.AT_LEAST_ONCE);

        operation.execute();

        verify(client, never()).pauseExecution(anyString(), anyString(), anyString());
        verify(executionManager, never()).suspendExecution();
        verify(executionManager).pollForOperationUpdates(anyString(), any());
    }

    @Test
    void pauseClientTokenIsStableAndUniquePerStepAndAttempt() {
        var first = StepOperation.pauseClientToken("arn", "step-1", 2);

        assertEquals(first, StepOperation.pauseClientToken("arn", "step-1", 2));
        assertNotEquals(first, StepOperation.pauseClientToken("arn", "step-1", 3));
        assertNotEquals(first, StepOperation.pauseClientToken("arn", "step-2", 2));
        assertNotEquals(first, StepOperation.pauseClientToken("other-arn", "step-1", 2));
        assertTrue(first.matches("[0-9a-f]{64}"));
    }

    @Test
    void unnamedStepUsesTheOperationIdInThePauseReason() {
        doThrow(new RuntimeException("stop")).when(executionManager).suspendExecution();
        var config = StepConfig.builder()
                .serDes(new JacksonSerDes())
                .retryStrategy((error, attempt) -> RetryDecision.retry(Duration.ofSeconds(5), true))
                .build();
        var operation = new StepOperation<>(
                OperationIdentifier.of(OPERATION_ID, null, OperationSubType.STEP),
                stepContext -> {
                    throw new IllegalStateException("boom");
                },
                TypeToken.get(String.class),
                config,
                durableContext);

        operation.execute();

        var reason = ArgumentCaptor.forClass(String.class);
        verify(client).pauseExecution(eq("arn"), anyString(), reason.capture());
        assertTrue(reason.getValue().contains("\"" + OPERATION_ID + "\""));
    }
}
