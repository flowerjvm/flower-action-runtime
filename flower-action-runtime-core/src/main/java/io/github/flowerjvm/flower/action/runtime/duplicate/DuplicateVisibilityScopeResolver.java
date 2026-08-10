package io.github.flowerjvm.flower.action.runtime.duplicate;

import io.github.flowerjvm.flower.action.runtime.ActionProposal;
import io.github.flowerjvm.flower.action.runtime.ExecutionContext;

/**
 * Adds a trusted visibility boundary to the mandatory tenant/action/idempotency duplicate scope.
 *
 * <p>The default empty value means that a completed result is shareable by every authorized request for the same
 * tenant, action id, and idempotency key. A host whose result is principal-restricted or resource-bound must return
 * a stable value such as an authenticated principal id or canonical resource identity. The mandatory tenant,
 * action, and idempotency components are always added by the policy and cannot be replaced by this resolver.</p>
 *
 * <p>Resolve only from trusted host context. Do not use an arbitrary action payload, AI output, or unverified
 * callback field as a visibility authority. The value must be deterministic across retries and restarts.</p>
 */
@FunctionalInterface
public interface DuplicateVisibilityScopeResolver {
    String resolve(ActionProposal proposal, ExecutionContext context);

    /**
     * Uses tenant-wide result visibility.
     */
    static DuplicateVisibilityScopeResolver tenantWide() {
        return (proposal, context) -> "";
    }

    /**
     * Separates completed results by the trusted execution principal.
     */
    static DuplicateVisibilityScopeResolver executionPrincipal() {
        return (proposal, context) -> {
            String userId = context.userId();
            if (userId.isBlank()) {
                throw new IllegalArgumentException("execution principal must not be blank");
            }
            return userId;
        };
    }
}
