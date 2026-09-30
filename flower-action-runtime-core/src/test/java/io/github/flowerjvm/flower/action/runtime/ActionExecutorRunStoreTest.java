package io.github.flowerjvm.flower.action.runtime;

import io.github.flowerjvm.flower.action.runtime.action.ActionDefinition;
import io.github.flowerjvm.flower.action.runtime.action.ActionDispatch;
import io.github.flowerjvm.flower.action.runtime.action.ActionEffect;
import io.github.flowerjvm.flower.action.runtime.action.ActionExecutionContext;
import io.github.flowerjvm.flower.action.runtime.action.ActionExecutor;
import io.github.flowerjvm.flower.action.runtime.action.ActionRiskLevel;
import io.github.flowerjvm.flower.action.runtime.action.AsyncActionExecutor;
import io.github.flowerjvm.flower.action.runtime.action.DeferredActionExecutor;
import io.github.flowerjvm.flower.action.runtime.action.InMemoryActionRegistry;
import io.github.flowerjvm.flower.action.runtime.action.SynchronousActionExecutor;
import io.github.flowerjvm.flower.action.runtime.policy.PolicyGate;
import io.github.flowerjvm.flower.action.runtime.run.ActionRun;
import io.github.flowerjvm.flower.action.runtime.run.ActionRunStatus;
import io.github.flowerjvm.flower.action.runtime.run.InMemoryRunStore;
import io.github.flowerjvm.flower.action.runtime.run.RunStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ActionExecutorRunStoreTest {
    @ParameterizedTest
    @EnumSource(Mode.class)
    void nonSynchronousOrUnspecifiedExecutorRequiresQueryableStoreBeforeDispatch(Mode mode) {
        AtomicInteger executions = new AtomicInteger();
        DefaultActionRuntime runtime = runtime(executor(mode, executions, new CompletableFuture<>()), RunStore.noop());

        ActionExecutionResult result = runtime.handle(proposal(), context());

        assertThat(result.code()).isEqualTo("RUN_STORE_REQUIRED_FOR_DEFERRED_EXECUTION");
        assertThat(result.retryDisposition()).isEqualTo(RetryDisposition.AFTER_CORRECTION);
        assertThat(executions).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void typedAndGenericDispatchModesStillWorkWithQueryableInMemoryStore(Mode mode) {
        AtomicInteger executions = new AtomicInteger();
        CompletableFuture<ActionExecutionResult> future = new CompletableFuture<>();
        InMemoryRunStore store = new InMemoryRunStore();
        DefaultActionRuntime runtime = runtime(executor(mode, executions, future), store);
        ActionExecutionResult success = ActionExecutionResult.succeeded(Map.of("done", true));

        ActionExecutionResult result = runtime.handle(proposal(), context());

        if (mode == Mode.GENERIC_COMPLETED) {
            assertThat(result).isEqualTo(success);
        } else {
            assertThat(result.status()).isEqualTo(ActionExecutionStatus.ACCEPTED);
            ActionRun waiting = store.find(context().runId()).orElseThrow();
            assertThat(waiting.status()).isEqualTo(ActionRunStatus.WAITING_EXTERNAL);
            if (mode == Mode.TYPED_ASYNC || mode == Mode.GENERIC_ASYNC) {
                assertThat(future.complete(success)).isTrue();
            } else {
                assertThat(runtime.complete(waiting.runId(), waiting.attemptToken(), success)).isEqualTo(success);
            }
        }
        assertThat(store.find(context().runId()).orElseThrow().result()).isEqualTo(success);
        assertThat(executions).hasValue(1);
    }

    @Test
    void explicitlySynchronousExecutorRetainsNoopStoreSupport() {
        AtomicInteger executions = new AtomicInteger();
        DefaultActionRuntime runtime = runtime(new SynchronousActionExecutor() {
            public ActionDefinition definition() { return actionDefinition(); }
            public ActionExecutionResult execute(ActionExecutionContext context) {
                executions.incrementAndGet();
                return ActionExecutionResult.succeeded(Map.of("done", true));
            }
        }, RunStore.noop());

        assertThat(runtime.handle(proposal(), context()).status()).isEqualTo(ActionExecutionStatus.SUCCEEDED);
        assertThat(executions).hasValue(1);
    }

    private enum Mode { TYPED_ASYNC, TYPED_DEFERRED, GENERIC_AWAITING, GENERIC_ASYNC, GENERIC_COMPLETED }

    private static ActionExecutor executor(Mode mode, AtomicInteger executions,
            CompletableFuture<ActionExecutionResult> future) {
        if (mode == Mode.TYPED_ASYNC) {
            return new AsyncActionExecutor() {
                public ActionDefinition definition() { return actionDefinition(); }
                public CompletionStage<ActionExecutionResult> executeAsync(ActionExecutionContext context) {
                    executions.incrementAndGet();
                    return future;
                }
            };
        }
        if (mode == Mode.TYPED_DEFERRED) {
            return new DeferredActionExecutor() {
                public ActionDefinition definition() { return actionDefinition(); }
                public ActionDispatch.Awaiting dispatchDeferred(ActionExecutionContext context) {
                    executions.incrementAndGet();
                    return ActionDispatch.awaiting("operation-1", null, Map.of());
                }
            };
        }
        return new ActionExecutor() {
            public ActionDefinition definition() { return actionDefinition(); }
            public ActionDispatch dispatch(ActionExecutionContext context) {
                executions.incrementAndGet();
                return switch (mode) {
                    case GENERIC_AWAITING -> ActionDispatch.awaiting("operation-1", null, Map.of());
                    case GENERIC_ASYNC -> ActionDispatch.async(future, "operation-1", null, Map.of());
                    case GENERIC_COMPLETED -> ActionDispatch.completed(ActionExecutionResult.succeeded(Map.of("done", true)));
                    default -> throw new AssertionError("Unexpected generic mode: " + mode);
                };
            }
        };
    }

    private static DefaultActionRuntime runtime(ActionExecutor executor, RunStore store) {
        return new DefaultActionRuntime(new InMemoryActionRegistry(List.of(executor)), null,
                PolicyGate.allowAll(), null, null, null, null, store);
    }

    private static ActionProposal proposal() {
        return ActionProposal.userFrom(ActionRequestChannel.COMMAND, "maintenance.run", Map.of(), "user-1");
    }

    private static ExecutionContext context() {
        return new ExecutionContext("tenant-1", "user-1", "run-1", "trace-1", Map.of());
    }

    private static ActionDefinition actionDefinition() {
        return new ActionDefinition("maintenance.run", "Run maintenance", "", ActionEffect.WRITE,
                ActionRiskLevel.MEDIUM, Set.of(ActionRequestChannel.COMMAND), Set.of(ActionProposerType.USER),
                Set.of(), false, false, true, "", "", Map.of());
    }
}
