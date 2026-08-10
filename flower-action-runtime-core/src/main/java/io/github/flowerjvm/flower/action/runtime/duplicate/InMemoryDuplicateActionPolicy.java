package io.github.flowerjvm.flower.action.runtime.duplicate;

import io.github.flowerjvm.flower.action.runtime.ActionExecutionResult;
import io.github.flowerjvm.flower.action.runtime.ActionProposal;
import io.github.flowerjvm.flower.action.runtime.ExecutionContext;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Owner-aware in-memory duplicate policy for tests, single-process applications, and local development.
 *
 * <p>Reservation, completion, and release use one atomic state transition per scope. A running reservation is owned
 * by the trusted execution {@code runId}; a stale owner cannot release a newer reservation or replace its completed
 * result. Reservations are scoped by tenant, action id, and idempotency key.</p>
 *
 * <p>This implementation is not durable and is unbounded: completed results do not survive process restart, are
 * never evicted, and make the map grow without a TTL. It also assumes a completed result is safely shareable within
 * the tenant/action scope. Use a host policy with a trusted principal or resource scope when that is not true, and
 * use a shared durable policy for multi-process or restart-sensitive deployments.</p>
 */
public final class InMemoryDuplicateActionPolicy implements DuplicateActionPolicy {
    private final ConcurrentMap<DuplicateScope, ScopeState> states = new ConcurrentHashMap<>();
    private final DuplicateVisibilityScopeResolver visibilityScopeResolver;

    public InMemoryDuplicateActionPolicy() {
        this(DuplicateVisibilityScopeResolver.tenantWide());
    }

    public InMemoryDuplicateActionPolicy(DuplicateVisibilityScopeResolver visibilityScopeResolver) {
        this.visibilityScopeResolver = Objects.requireNonNull(
                visibilityScopeResolver,
                "visibilityScopeResolver must not be null");
    }

    @Override
    public DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context) {
        DuplicateScope scope = scope(proposal, context);
        String ownerRunId = context.runId();
        AtomicReference<DuplicateActionDecision> decision = new AtomicReference<>();
        states.compute(scope, (ignored, current) -> {
            if (current == null) {
                decision.set(DuplicateActionDecision.accept());
                return ScopeState.running(ownerRunId);
            }
            if (current.completed()) {
                decision.set(DuplicateActionDecision.returnExisting(current.result()));
                return current;
            }
            decision.set(DuplicateActionDecision.reject(
                    "Duplicate action is already running: " + proposal.idempotencyKey()));
            return current;
        });
        return Objects.requireNonNull(decision.get(), "duplicate decision must not be null");
    }

    @Override
    public void complete(
            ActionProposal proposal,
            ExecutionContext context,
            ActionExecutionResult result) {
        Objects.requireNonNull(result, "result must not be null");
        if (!result.terminal()) {
            throw new IllegalArgumentException("completed duplicate result must be terminal");
        }
        DuplicateScope scope = scope(proposal, context);
        String ownerRunId = context.runId();
        states.computeIfPresent(scope, (ignored, current) -> current.runningOwnedBy(ownerRunId)
                ? ScopeState.completed(ownerRunId, result)
                : current);
    }

    @Override
    public void release(ActionProposal proposal, ExecutionContext context, Throwable cause) {
        DuplicateScope scope = scope(proposal, context);
        String ownerRunId = context.runId();
        states.computeIfPresent(scope, (ignored, current) -> current.runningOwnedBy(ownerRunId)
                ? null
                : current);
    }

    private record ScopeState(String ownerRunId, ActionExecutionResult result) {
        private ScopeState {
            ownerRunId = Objects.requireNonNull(ownerRunId, "ownerRunId must not be null");
        }

        private static ScopeState running(String ownerRunId) {
            return new ScopeState(ownerRunId, null);
        }

        private static ScopeState completed(String ownerRunId, ActionExecutionResult result) {
            return new ScopeState(ownerRunId, Objects.requireNonNull(result, "result must not be null"));
        }

        private boolean completed() {
            return result != null;
        }

        private boolean runningOwnedBy(String candidateOwnerRunId) {
            return !completed() && ownerRunId.equals(candidateOwnerRunId);
        }
    }

    private DuplicateScope scope(ActionProposal proposal, ExecutionContext context) {
        Objects.requireNonNull(proposal, "proposal must not be null");
        Objects.requireNonNull(context, "context must not be null");
        String visibilityScope = Objects.requireNonNull(
                visibilityScopeResolver.resolve(proposal, context),
                "visibilityScopeResolver result must not be null").trim();
        return new DuplicateScope(
                context.tenantId(),
                proposal.actionId(),
                proposal.idempotencyKey(),
                visibilityScope);
    }

    private record DuplicateScope(
            String tenantId,
            String actionId,
            String idempotencyKey,
            String visibilityScope) {
    }
}
