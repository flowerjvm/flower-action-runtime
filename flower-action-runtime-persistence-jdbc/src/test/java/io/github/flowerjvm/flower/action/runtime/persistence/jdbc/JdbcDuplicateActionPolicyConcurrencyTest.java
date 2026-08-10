package io.github.flowerjvm.flower.action.runtime.persistence.jdbc;

import io.github.flowerjvm.flower.action.runtime.ActionExecutionResult;
import io.github.flowerjvm.flower.action.runtime.ActionExecutionStatus;
import io.github.flowerjvm.flower.action.runtime.ActionProposerType;
import io.github.flowerjvm.flower.action.runtime.ActionProposal;
import io.github.flowerjvm.flower.action.runtime.ActionRequestChannel;
import io.github.flowerjvm.flower.action.runtime.DefaultActionRuntime;
import io.github.flowerjvm.flower.action.runtime.ExecutionContext;
import io.github.flowerjvm.flower.action.runtime.action.ActionDefinition;
import io.github.flowerjvm.flower.action.runtime.action.ActionEffect;
import io.github.flowerjvm.flower.action.runtime.action.ActionExecutionContext;
import io.github.flowerjvm.flower.action.runtime.action.ActionRiskLevel;
import io.github.flowerjvm.flower.action.runtime.action.InMemoryActionRegistry;
import io.github.flowerjvm.flower.action.runtime.action.SynchronousActionExecutor;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecision;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecisionType;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcDuplicateActionPolicyConcurrencyTest {
    @Test
    void concurrentDatabaseConnectionsCreateExactlyOneReservation() throws Exception {
        DataSource dataSource = dataSource();
        List<Callable<DuplicateActionDecisionType>> contenders = new ArrayList<>();
        for (int contender = 0; contender < 16; contender++) {
            int id = contender;
            contenders.add(() -> JdbcDuplicateActionPolicy.create(dataSource).reserve(
                    proposal("proposal-" + id),
                    context("run-" + id)).type());
        }

        List<DuplicateActionDecisionType> decisions = runConcurrently(contenders);

        assertThat(decisions).filteredOn(DuplicateActionDecisionType.ACCEPT::equals).hasSize(1);
        assertThat(decisions).filteredOn(DuplicateActionDecisionType.REJECT::equals).hasSize(15);
    }

    @RepeatedTest(10)
    void fullPipelineReserveRacingWithCompletionExecutesOneSideEffect() throws Exception {
        DataSource dataSource = dataSource();
        AtomicInteger sideEffects = new AtomicInteger();
        ActionExecutionResult canonicalResult = ActionExecutionResult.succeeded(Map.of("result", "canonical"));
        SynchronousActionExecutor executor = executor(sideEffects, canonicalResult);
        TransitionCoordinator coordinator = new TransitionCoordinator();
        DuplicateActionPolicy firstPolicy = new CoordinatedPolicy(
                JdbcDuplicateActionPolicy.create(dataSource),
                coordinator,
                "run-a",
                "run-b");
        DuplicateActionPolicy secondPolicy = new CoordinatedPolicy(
                JdbcDuplicateActionPolicy.create(dataSource),
                coordinator,
                "run-a",
                "run-b");
        DefaultActionRuntime firstRuntime = runtime(executor, firstPolicy);
        DefaultActionRuntime secondRuntime = runtime(executor, secondPolicy);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<ActionExecutionResult> first = threads.submit(() -> firstRuntime.handle(
                    proposal("proposal-a"),
                    context("run-a")));
            assertThat(coordinator.completionReady.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ActionExecutionResult> competing = threads.submit(() -> secondRuntime.handle(
                    proposal("proposal-b"),
                    context("run-b")));
            assertThat(coordinator.competingReserveReady.await(5, TimeUnit.SECONDS)).isTrue();
            coordinator.transitionStart.countDown();

            ActionExecutionResult firstResult = first.get(5, TimeUnit.SECONDS);
            ActionExecutionResult competingResult = competing.get(5, TimeUnit.SECONDS);
            ActionExecutionResult laterResult = firstRuntime.handle(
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
            assertThat(coordinator.acceptedReservations).hasValue(1);
            assertThat(sideEffects).hasValue(1);
        } finally {
            coordinator.transitionStart.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @RepeatedTest(10)
    void staleOwnerOperationsRacingWithNewReservationCannotBreakOwnership() throws Exception {
        DataSource dataSource = dataSource();
        JdbcDuplicateActionPolicy ownerAPolicy = JdbcDuplicateActionPolicy.create(dataSource);
        JdbcDuplicateActionPolicy ownerBPolicy = JdbcDuplicateActionPolicy.create(dataSource);
        ActionProposal proposalA = proposal("proposal-a");
        ActionProposal proposalB = proposal("proposal-b");
        ExecutionContext ownerA = context("run-a");
        ExecutionContext ownerB = context("run-b");
        ActionExecutionResult staleResult = ActionExecutionResult.succeeded(Map.of("owner", "a"));
        ActionExecutionResult ownerBResult = ActionExecutionResult.succeeded(Map.of("owner", "b"));

        assertThat(ownerAPolicy.reserve(proposalA, ownerA).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        ownerAPolicy.release(proposalA, ownerA, new IllegalStateException("known pre-dispatch failure"));

        List<Object> results = runConcurrently(List.of(
                () -> ownerBPolicy.reserve(proposalB, ownerB),
                () -> {
                    ownerAPolicy.complete(proposalA, ownerA, staleResult);
                    return Boolean.TRUE;
                },
                () -> {
                    ownerAPolicy.release(proposalA, ownerA, new IllegalStateException("delayed release"));
                    return Boolean.TRUE;
                }));

        assertThat(((DuplicateActionDecision) results.get(0)).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(ownerAPolicy.reserve(proposal("proposal-c"), context("run-c")).type())
                .isEqualTo(DuplicateActionDecisionType.REJECT);
        ownerBPolicy.complete(proposalB, ownerB, ownerBResult);
        ownerAPolicy.complete(proposalA, ownerA, staleResult);
        assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                        proposal("proposal-d"),
                        context("run-d"))
                .existingResult()).isEqualTo(ownerBResult);
    }

    private static DefaultActionRuntime runtime(
            SynchronousActionExecutor executor,
            DuplicateActionPolicy duplicateActionPolicy) {
        return new DefaultActionRuntime(
                new InMemoryActionRegistry(List.of(executor)),
                null,
                null,
                null,
                duplicateActionPolicy,
                null,
                null);
    }

    private static SynchronousActionExecutor executor(
            AtomicInteger sideEffects,
            ActionExecutionResult canonicalResult) {
        return new SynchronousActionExecutor() {
            @Override
            public ActionDefinition definition() {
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

            @Override
            public ActionExecutionResult execute(ActionExecutionContext context) {
                sideEffects.incrementAndGet();
                return canonicalResult;
            }
        };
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

    private static <T> List<T> runConcurrently(List<? extends Callable<? extends T>> tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        CyclicBarrier start = new CyclicBarrier(tasks.size());
        List<Future<? extends T>> futures = new ArrayList<>();
        try {
            for (Callable<? extends T> task : tasks) {
                futures.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<? extends T> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
            return List.copyOf(results);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static DataSource dataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            String schema = new String(
                    JdbcDuplicateActionPolicyConcurrencyTest.class.getClassLoader()
                            .getResourceAsStream("db/action_duplicate/h2.sql")
                            .readAllBytes(),
                    StandardCharsets.UTF_8);
            for (String sql : schema.split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
        } catch (IOException | SQLException exception) {
            throw new IllegalStateException("Failed to apply H2 duplicate schema", exception);
        }
        return dataSource;
    }

    private static final class TransitionCoordinator {
        private final CountDownLatch completionReady = new CountDownLatch(1);
        private final CountDownLatch competingReserveReady = new CountDownLatch(1);
        private final CountDownLatch transitionStart = new CountDownLatch(1);
        private final AtomicInteger acceptedReservations = new AtomicInteger();
    }

    private record CoordinatedPolicy(
            DuplicateActionPolicy delegate,
            TransitionCoordinator coordinator,
            String completingRunId,
            String competingRunId) implements DuplicateActionPolicy {
        @Override
        public DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context) {
            if (competingRunId.equals(context.runId())) {
                coordinator.competingReserveReady.countDown();
                awaitTransitionStart();
            }
            DuplicateActionDecision decision = delegate.reserve(proposal, context);
            if (decision.type() == DuplicateActionDecisionType.ACCEPT) {
                coordinator.acceptedReservations.incrementAndGet();
            }
            return decision;
        }

        @Override
        public void complete(
                ActionProposal proposal,
                ExecutionContext context,
                ActionExecutionResult result) {
            if (completingRunId.equals(context.runId())) {
                coordinator.completionReady.countDown();
                awaitTransitionStart();
            }
            delegate.complete(proposal, context, result);
        }

        @Override
        public void release(ActionProposal proposal, ExecutionContext context, Throwable cause) {
            delegate.release(proposal, context, cause);
        }

        private void awaitTransitionStart() {
            try {
                if (!coordinator.transitionStart.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to race JDBC duplicate transitions");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while racing JDBC duplicate transitions", exception);
            }
        }
    }
}
