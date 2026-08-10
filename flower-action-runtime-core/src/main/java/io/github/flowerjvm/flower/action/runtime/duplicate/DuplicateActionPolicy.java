package io.github.flowerjvm.flower.action.runtime.duplicate;

import io.github.flowerjvm.flower.action.runtime.ActionExecutionResult;
import io.github.flowerjvm.flower.action.runtime.ActionProposal;
import io.github.flowerjvm.flower.action.runtime.ExecutionContext;

/**
 * Reserves and finalizes host-scoped idempotency keys.
 *
 * <p>A stateful implementation that suppresses concurrent duplicates must treat reservation, completion, and
 * release as one atomic state machine for each duplicate scope. The reservation owner should come from trusted
 * execution identity, normally {@link ExecutionContext#runId()}. Only that owner may complete or release a running
 * reservation, and delayed or repeated calls from an older owner must not alter a newer reservation or overwrite a
 * completed result.</p>
 *
 * <p>Returning {@link DuplicateActionDecisionType#ACCEPT} authorizes the caller to dispatch the action. A repeated
 * reserve call must therefore not return another {@code ACCEPT} merely because it carries the same owner run id.
 * Implementations that return cached results must scope them by at least tenant, action id, and idempotency key, and
 * add a trusted principal or resource boundary when the result is not tenant-wide. A host can use
 * {@link DuplicateVisibilityScopeResolver} to supply that additional boundary to policies that support it.</p>
 */
public interface DuplicateActionPolicy {
    DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context);

    /**
     * Finalizes an accepted reservation with the supplied result.
     *
     * <p>Stateful implementations must preserve the first owner-confirmed terminal truth. A stale or repeated
     * completion must be idempotent and must not replace that result. The supplied result must be terminal. A
     * retry disposition describes whether a later, explicitly created action attempt may be meaningful; it must
     * not implicitly release this idempotency reservation.</p>
     */
    void complete(ActionProposal proposal, ExecutionContext context, ActionExecutionResult result);

    /**
     * Releases an accepted reservation without caching a result.
     *
     * <p>Approval waits keep their reservation until the run resumes and reaches a terminal result. Implementations
     * must make this operation owner-aware and idempotent.</p>
     */
    void release(ActionProposal proposal, ExecutionContext context, Throwable cause);

    static DuplicateActionPolicy acceptAll() {
        return new DuplicateActionPolicy() {
            @Override
            public DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context) {
                return DuplicateActionDecision.accept();
            }

            @Override
            public void complete(
                    ActionProposal proposal,
                    ExecutionContext context,
                    ActionExecutionResult result) {
                // no-op
            }

            @Override
            public void release(ActionProposal proposal, ExecutionContext context, Throwable cause) {
                // no-op
            }
        };
    }
}
