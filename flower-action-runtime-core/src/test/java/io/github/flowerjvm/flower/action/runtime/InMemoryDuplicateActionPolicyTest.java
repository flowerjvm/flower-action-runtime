package io.github.flowerjvm.flower.action.runtime;

import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecisionType;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateVisibilityScopeResolver;
import io.github.flowerjvm.flower.action.runtime.duplicate.InMemoryDuplicateActionPolicy;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryDuplicateActionPolicyTest {
    @Test
    void sameIdempotencyKeyIsIndependentAcrossTenants() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
        ActionProposal tenantOneProposal = proposal("proposal-1", "maintenance.run", "shared-key");
        ActionProposal tenantTwoProposal = proposal("proposal-2", "maintenance.run", "shared-key");
        ExecutionContext tenantOne = context("tenant-1", "run-1");
        ExecutionContext tenantTwo = context("tenant-2", "run-2");

        assertThat(policy.reserve(tenantOneProposal, tenantOne).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(tenantTwoProposal, tenantTwo).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);

        ActionExecutionResult tenantOneResult = ActionExecutionResult.succeeded(Map.of("tenant", "one"));
        ActionExecutionResult tenantTwoResult = ActionExecutionResult.succeeded(Map.of("tenant", "two"));
        policy.complete(tenantOneProposal, tenantOne, tenantOneResult);
        policy.complete(tenantTwoProposal, tenantTwo, tenantTwoResult);

        assertThat(policy.reserve(
                        proposal("proposal-3", "maintenance.run", "shared-key"),
                        context("tenant-1", "run-3"))
                .existingResult()).isEqualTo(tenantOneResult);
        assertThat(policy.reserve(
                        proposal("proposal-4", "maintenance.run", "shared-key"),
                        context("tenant-2", "run-4"))
                .existingResult()).isEqualTo(tenantTwoResult);
    }

    @Test
    void sameIdempotencyKeyIsIndependentAcrossActions() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
        ExecutionContext context = context("tenant-1", "run-1");

        assertThat(policy.reserve(proposal("proposal-1", "cache.clear", "shared-key"), context).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(proposal("proposal-2", "vpn.rotate", "shared-key"), context).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    @Test
    void sameTenantActionAndIdempotencyKeyStillRejectsConcurrentDuplicate() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
        ExecutionContext firstOwner = context("tenant-1", "run-1");
        ExecutionContext secondOwner = context("tenant-1", "run-2");

        assertThat(policy.reserve(proposal("proposal-1", "cache.clear", "shared-key"), firstOwner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(proposal("proposal-2", "cache.clear", "shared-key"), secondOwner).type())
                .isEqualTo(DuplicateActionDecisionType.REJECT);
    }

    @Test
    void resourceBoundVisibilityDoesNotReturnAnotherResourcesResult() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy(
                (proposal, context) -> (String) context.metadata().get("resource.id"));
        ActionProposal resourceAProposal = proposal("proposal-a", "cache.clear", "shared-key");
        ActionProposal resourceBProposal = proposal("proposal-b", "cache.clear", "shared-key");
        ExecutionContext resourceAOwner = resourceContext("resource-a", "run-a");
        ExecutionContext resourceBOwner = resourceContext("resource-b", "run-b");
        ActionExecutionResult resourceAResult = ActionExecutionResult.succeeded(Map.of("resource", "a"));
        ActionExecutionResult resourceBResult = ActionExecutionResult.succeeded(Map.of("resource", "b"));

        assertThat(policy.reserve(resourceAProposal, resourceAOwner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.complete(resourceAProposal, resourceAOwner, resourceAResult);

        assertThat(policy.reserve(resourceBProposal, resourceBOwner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.complete(resourceBProposal, resourceBOwner, resourceBResult);

        assertThat(policy.reserve(
                        proposal("proposal-a-retry", "cache.clear", "shared-key"),
                        resourceContext("resource-a", "run-a-retry"))
                .existingResult()).isEqualTo(resourceAResult);
        assertThat(policy.reserve(
                        proposal("proposal-b-retry", "cache.clear", "shared-key"),
                        resourceContext("resource-b", "run-b-retry"))
                .existingResult()).isEqualTo(resourceBResult);
    }

    @Test
    void principalVisibilityConvenienceSeparatesAuthorizedPrincipals() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy(
                DuplicateVisibilityScopeResolver.executionPrincipal());
        ActionProposal first = proposal("proposal-a", "cache.clear", "shared-key");
        ActionProposal second = proposal("proposal-b", "cache.clear", "shared-key");

        assertThat(policy.reserve(first, context("tenant-1", "user-a", "run-a")).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(second, context("tenant-1", "user-b", "run-b")).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    @Test
    void repeatedReserveBySameOwnerDoesNotAuthorizeSecondDispatch() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
        ActionProposal proposal = proposal("proposal-1", "cache.clear", "shared-key");
        ExecutionContext owner = context("tenant-1", "run-1");

        assertThat(policy.reserve(proposal, owner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(proposal, owner).type())
                .isEqualTo(DuplicateActionDecisionType.REJECT);
    }

    @Test
    void reserveRacingWithCompletionNeverAcceptsASecondOwner() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 100; iteration++) {
                InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
                ActionProposal first = proposal("proposal-a-" + iteration, "cache.clear", "shared-key");
                ActionProposal duplicate = proposal("proposal-b-" + iteration, "cache.clear", "shared-key");
                ExecutionContext firstOwner = context("tenant-1", "run-a-" + iteration);
                ExecutionContext secondOwner = context("tenant-1", "run-b-" + iteration);
                ActionExecutionResult result = ActionExecutionResult.succeeded(Map.of("iteration", iteration));
                CyclicBarrier start = new CyclicBarrier(2);

                assertThat(policy.reserve(first, firstOwner).type())
                        .isEqualTo(DuplicateActionDecisionType.ACCEPT);

                Future<?> completion = executor.submit(() -> {
                    await(start);
                    policy.complete(first, firstOwner, result);
                });
                Future<DuplicateActionDecisionType> competingReserve = executor.submit(() -> {
                    await(start);
                    return policy.reserve(duplicate, secondOwner).type();
                });

                assertThat(competingReserve.get(5, TimeUnit.SECONDS))
                        .isIn(DuplicateActionDecisionType.REJECT, DuplicateActionDecisionType.RETURN_EXISTING);
                completion.get(5, TimeUnit.SECONDS);
                assertThat(policy.reserve(
                                proposal("proposal-c-" + iteration, "cache.clear", "shared-key"),
                                context("tenant-1", "run-c-" + iteration))
                        .existingResult()).isEqualTo(result);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void staleCompleteAndReleaseCannotAlterANewerOwner() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
        ActionProposal proposalA = proposal("proposal-a", "cache.clear", "shared-key");
        ActionProposal proposalB = proposal("proposal-b", "cache.clear", "shared-key");
        ActionProposal proposalC = proposal("proposal-c", "cache.clear", "shared-key");
        ExecutionContext ownerA = context("tenant-1", "run-a");
        ExecutionContext ownerB = context("tenant-1", "run-b");
        ExecutionContext ownerC = context("tenant-1", "run-c");
        ActionExecutionResult resultA = ActionExecutionResult.succeeded(Map.of("owner", "a"));
        ActionExecutionResult resultB = ActionExecutionResult.succeeded(Map.of("owner", "b"));

        assertThat(policy.reserve(proposalA, ownerA).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.release(proposalA, ownerA, new IllegalStateException("first attempt stopped"));
        assertThat(policy.reserve(proposalB, ownerB).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);

        policy.release(proposalA, ownerA, new IllegalStateException("delayed release"));
        policy.complete(proposalA, ownerA, resultA);
        assertThat(policy.reserve(proposalC, ownerC).type())
                .isEqualTo(DuplicateActionDecisionType.REJECT);

        policy.complete(proposalB, ownerB, resultB);
        policy.complete(proposalA, ownerA, resultA);
        assertThat(policy.reserve(proposalC, ownerC).existingResult()).isEqualTo(resultB);
    }

    @Test
    void repeatedCompletionPreservesTheFirstTerminalResult() {
        InMemoryDuplicateActionPolicy policy = new InMemoryDuplicateActionPolicy();
        ActionProposal proposal = proposal("proposal-a", "cache.clear", "shared-key");
        ExecutionContext owner = context("tenant-1", "run-a");
        ActionExecutionResult firstResult = ActionExecutionResult.succeeded(Map.of("result", "first"));
        ActionExecutionResult laterResult = ActionExecutionResult.succeeded(Map.of("result", "later"));

        assertThat(policy.reserve(proposal, owner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.complete(proposal, owner, firstResult);
        policy.complete(proposal, owner, laterResult);

        assertThat(policy.reserve(
                        proposal("proposal-b", "cache.clear", "shared-key"),
                        context("tenant-1", "run-b"))
                .existingResult()).isEqualTo(firstResult);
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while coordinating duplicate transition", exception);
        } catch (BrokenBarrierException | java.util.concurrent.TimeoutException exception) {
            throw new AssertionError("Timed out while coordinating duplicate transition", exception);
        }
    }

    private static ActionProposal proposal(String proposalId, String actionId, String idempotencyKey) {
        return ActionProposal.builder(actionId)
                .proposalId(proposalId)
                .requestChannel(ActionRequestChannel.INTERNAL)
                .proposerType(ActionProposerType.SERVICE)
                .requesterId("service-1")
                .idempotencyKey(idempotencyKey)
                .build();
    }

    private static ExecutionContext context(String tenantId, String runId) {
        return context(tenantId, "user-1", runId);
    }

    private static ExecutionContext context(String tenantId, String userId, String runId) {
        return new ExecutionContext(tenantId, userId, runId, runId + "-trace", Map.of());
    }

    private static ExecutionContext resourceContext(String resourceId, String runId) {
        return new ExecutionContext(
                "tenant-1",
                "user-1",
                runId,
                runId + "-trace",
                Map.of("resource.id", resourceId));
    }
}
