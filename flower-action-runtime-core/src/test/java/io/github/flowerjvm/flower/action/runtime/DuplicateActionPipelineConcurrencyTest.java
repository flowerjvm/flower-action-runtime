package io.github.flowerjvm.flower.action.runtime;

import io.github.flowerjvm.flower.action.runtime.action.ActionDefinition;
import io.github.flowerjvm.flower.action.runtime.action.ActionEffect;
import io.github.flowerjvm.flower.action.runtime.action.ActionExecutionContext;
import io.github.flowerjvm.flower.action.runtime.action.ActionRiskLevel;
import io.github.flowerjvm.flower.action.runtime.action.InMemoryActionRegistry;
import io.github.flowerjvm.flower.action.runtime.action.SynchronousActionExecutor;
import io.github.flowerjvm.flower.action.runtime.audit.AuditEventType;
import io.github.flowerjvm.flower.action.runtime.audit.AuditSink;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecision;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecisionType;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionPolicy;
import io.github.flowerjvm.flower.action.runtime.duplicate.InMemoryDuplicateActionPolicy;
import io.github.flowerjvm.flower.action.runtime.run.ActionRunStatus;
import io.github.flowerjvm.flower.action.runtime.run.InMemoryRunStore;
import org.junit.jupiter.api.RepeatedTest;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DuplicateActionPipelineConcurrencyTest {
    @RepeatedTest(25)
    void reserveRacingWithCompletionExecutesTheRegisteredSideEffectOnce() throws Exception {
        assertReserveCompletionRace(AuditSink.noop());
    }

    @RepeatedTest(25)
    void reserveRacingWithCompletionAfterAuditFailureStillExecutesTheSideEffectOnce() throws Exception {
        assertReserveCompletionRace(event -> {
            if (event.type() == AuditEventType.ACTION_EXECUTION_COMPLETED) {
                throw new IllegalStateException("completion audit unavailable");
            }
        });
    }

    private static void assertReserveCompletionRace(AuditSink auditSink) throws Exception {
        AtomicInteger sideEffects = new AtomicInteger();
        InMemoryRunStore store = new InMemoryRunStore();
        ActionExecutionResult canonicalResult = ActionExecutionResult.succeeded(Map.of("result", "canonical"));
        ActionDefinition definition = definition();
        SynchronousActionExecutor executor = new SynchronousActionExecutor() {
            @Override
            public ActionDefinition definition() {
                return definition;
            }

            @Override
            public ActionExecutionResult execute(ActionExecutionContext context) {
                sideEffects.incrementAndGet();
                return canonicalResult;
            }
        };
        CoordinatedDuplicateActionPolicy duplicates = new CoordinatedDuplicateActionPolicy(
                new InMemoryDuplicateActionPolicy(),
                "run-a",
                "run-b");
        DefaultActionRuntime runtime = new DefaultActionRuntime(
                new InMemoryActionRegistry(List.of(executor)),
                null,
                null,
                null,
                duplicates,
                auditSink,
                null,
                store);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<ActionExecutionResult> first = threads.submit(() -> runtime.handle(
                    proposal("proposal-a"),
                    context("run-a")));
            assertThat(duplicates.awaitCompletionReady()).isTrue();

            Future<ActionExecutionResult> competing = threads.submit(() -> runtime.handle(
                    proposal("proposal-b"),
                    context("run-b")));
            assertThat(duplicates.awaitCompetingReserveReady()).isTrue();
            duplicates.releaseTransitions();

            ActionExecutionResult firstResult = first.get(5, TimeUnit.SECONDS);
            ActionExecutionResult competingResult = competing.get(5, TimeUnit.SECONDS);
            ActionExecutionResult laterResult = runtime.handle(
                    proposal("proposal-c"),
                    context("run-c"));

            assertThat(firstResult).isEqualTo(canonicalResult);
            assertThat(competingResult.status())
                    .isIn(ActionExecutionStatus.DENIED, ActionExecutionStatus.SUCCEEDED);
            if (competingResult.status() == ActionExecutionStatus.SUCCEEDED) {
                assertThat(competingResult).isEqualTo(canonicalResult);
            } else {
                assertThat(competingResult.code()).isEqualTo("DUPLICATE_ACTION");
            }
            assertThat(laterResult).isEqualTo(canonicalResult);
            assertThat(duplicates.acceptedReservations()).hasValue(1);
            assertThat(sideEffects).hasValue(1);
            assertThat(store.find("run-a").orElseThrow().status()).isEqualTo(ActionRunStatus.SUCCEEDED);
            assertThat(store.find("run-a").orElseThrow().result()).isEqualTo(canonicalResult);
        } finally {
            duplicates.releaseTransitions();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static ActionDefinition definition() {
        return new ActionDefinition(
                "maintenance.run",
                "Maintenance run",
                "",
                ActionEffect.WRITE,
                ActionRiskLevel.MEDIUM,
                Set.of(ActionRequestChannel.INTERNAL),
                Set.of(ActionProposerType.SERVICE),
                Set.of(),
                false,
                false,
                true,
                "",
                "",
                Map.of());
    }

    private static ActionProposal proposal(String proposalId) {
        return ActionProposal.builder("maintenance.run")
                .proposalId(proposalId)
                .requestChannel(ActionRequestChannel.INTERNAL)
                .proposerType(ActionProposerType.SERVICE)
                .requesterId("maintenance-service")
                .idempotencyKey("shared-operation")
                .build();
    }

    private static ExecutionContext context(String runId) {
        return new ExecutionContext("tenant-1", "service-1", runId, runId + "-trace", Map.of());
    }

    private static final class CoordinatedDuplicateActionPolicy implements DuplicateActionPolicy {
        private final DuplicateActionPolicy delegate;
        private final String completingRunId;
        private final String competingRunId;
        private final CountDownLatch completionReady = new CountDownLatch(1);
        private final CountDownLatch competingReserveReady = new CountDownLatch(1);
        private final CountDownLatch transitionStart = new CountDownLatch(1);
        private final AtomicInteger acceptedReservations = new AtomicInteger();

        private CoordinatedDuplicateActionPolicy(
                DuplicateActionPolicy delegate,
                String completingRunId,
                String competingRunId) {
            this.delegate = delegate;
            this.completingRunId = completingRunId;
            this.competingRunId = competingRunId;
        }

        @Override
        public DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context) {
            if (competingRunId.equals(context.runId())) {
                competingReserveReady.countDown();
                awaitTransitionStart();
            }
            DuplicateActionDecision decision = delegate.reserve(proposal, context);
            if (decision.type() == DuplicateActionDecisionType.ACCEPT) {
                acceptedReservations.incrementAndGet();
            }
            return decision;
        }

        @Override
        public void complete(
                ActionProposal proposal,
                ExecutionContext context,
                ActionExecutionResult result) {
            if (completingRunId.equals(context.runId())) {
                completionReady.countDown();
                awaitTransitionStart();
            }
            delegate.complete(proposal, context, result);
        }

        @Override
        public void release(ActionProposal proposal, ExecutionContext context, Throwable cause) {
            delegate.release(proposal, context, cause);
        }

        private boolean awaitCompletionReady() throws InterruptedException {
            return completionReady.await(5, TimeUnit.SECONDS);
        }

        private boolean awaitCompetingReserveReady() throws InterruptedException {
            return competingReserveReady.await(5, TimeUnit.SECONDS);
        }

        private void releaseTransitions() {
            transitionStart.countDown();
        }

        private AtomicInteger acceptedReservations() {
            return acceptedReservations;
        }

        private void awaitTransitionStart() {
            try {
                if (!transitionStart.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to race duplicate transitions");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while racing duplicate transitions", exception);
            }
        }
    }
}
