package io.github.flowerjvm.flower.action.runtime.action;

import io.github.flowerjvm.flower.action.runtime.ActionExecutionResult;

/**
 * Common contract for a registered action execution mode.
 *
 * <p>Implement one of {@link SynchronousActionExecutor}, {@link AsyncActionExecutor}, or
 * {@link DeferredActionExecutor} unless a host intentionally provides its own {@link ActionDispatch} mode.</p>
 *
 * <p>A custom implementation of this common contract requires a queryable RunStore before dispatch, even when it
 * normally returns {@link ActionDispatch.Completed}. Use {@code SynchronousActionExecutor} to declare purely
 * synchronous work that can run without a queryable store.</p>
 */
public interface ActionExecutor {
    ActionDefinition definition();

    ActionDispatch dispatch(ActionExecutionContext context);

    default ActionExecutionResult dryRun(ActionExecutionContext context) {
        return ActionExecutionResult.succeeded(java.util.Map.of("dryRun", true));
    }
}
