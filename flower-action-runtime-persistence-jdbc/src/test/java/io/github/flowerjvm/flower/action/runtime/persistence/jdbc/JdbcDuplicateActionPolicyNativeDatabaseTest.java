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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "flower.action.runtime.nativeDatabaseTests", matches = "true")
class JdbcDuplicateActionPolicyNativeDatabaseTest {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer(
            DockerImageName.parse("postgres:17.10-alpine"))
            .withDatabaseName("action_runtime")
            .withUsername("action_runtime")
            .withPassword("action_runtime");
    private static final MySQLContainer MYSQL = new MySQLContainer(
            DockerImageName.parse("mysql:8.4.6"))
            .withDatabaseName("action_runtime")
            .withUsername("action_runtime")
            .withPassword("action_runtime");

    @BeforeAll
    static void startDatabases() {
        POSTGRESQL.start();
        MYSQL.start();
    }

    @AfterAll
    static void stopDatabases() {
        MYSQL.stop();
        POSTGRESQL.stop();
    }

    @Test
    void postgresqlNativeSchemaAndConcurrencyContract() throws Exception {
        verifyDatabase(
                new DriverManagerDataSource(
                        POSTGRESQL.getJdbcUrl(),
                        POSTGRESQL.getUsername(),
                        POSTGRESQL.getPassword()),
                "db/action_duplicate/postgresql.sql",
                "db/action_duplicate/migration/postgresql-add-action-duplicate.sql");
    }

    @Test
    void mysqlNativeSchemaAndConcurrencyContract() throws Exception {
        verifyDatabase(
                new DriverManagerDataSource(
                        MYSQL.getJdbcUrl(),
                        MYSQL.getUsername(),
                        MYSQL.getPassword()),
                "db/action_duplicate/mysql.sql",
                "db/action_duplicate/migration/mysql-add-action-duplicate.sql");
    }

    private static void verifyDatabase(
            DataSource dataSource,
            String schemaResource,
            String migrationResource) throws Exception {
        applyResource(dataSource, schemaResource);
        verifyConcurrentReservationAndRestart(dataSource);
        verifyStaleOwnerAbaSafety(dataSource);
        verifyFullPipelineRace(dataSource);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP TABLE action_duplicate");
        }
        applyResource(dataSource, migrationResource);
        assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                        proposal("migration-proposal", "migration-key"),
                        context("migration-run")).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    private static void verifyConcurrentReservationAndRestart(DataSource dataSource) throws Exception {
        List<Callable<ReservationOutcome>> contenders = new ArrayList<>();
        for (int contender = 0; contender < 16; contender++) {
            int id = contender;
            contenders.add(() -> {
                ActionProposal proposal = proposal("proposal-" + id, "concurrent-key");
                ExecutionContext context = context("concurrent-run-" + id);
                DuplicateActionDecision decision = JdbcDuplicateActionPolicy.create(dataSource)
                        .reserve(proposal, context);
                return new ReservationOutcome(proposal, context, decision.type());
            });
        }

        List<ReservationOutcome> outcomes = runConcurrently(contenders);
        List<ReservationOutcome> accepted = outcomes.stream()
                .filter(outcome -> outcome.type() == DuplicateActionDecisionType.ACCEPT)
                .toList();
        assertThat(accepted).hasSize(1);
        assertThat(outcomes).filteredOn(outcome -> outcome.type() == DuplicateActionDecisionType.REJECT)
                .hasSize(15);

        ReservationOutcome winner = accepted.getFirst();
        ActionExecutionResult canonicalResult = ActionExecutionResult.succeeded(
                Map.of("owner", winner.context().runId(), "native", true));
        JdbcDuplicateActionPolicy.create(dataSource).complete(
                winner.proposal(),
                winner.context(),
                canonicalResult);

        JdbcDuplicateActionPolicy restartedPolicy = JdbcDuplicateActionPolicy.create(dataSource);
        assertThat(restartedPolicy.reserve(
                        proposal("restart-proposal", "concurrent-key"),
                        context("restart-run"))
                .existingResult()).isEqualTo(canonicalResult);
        assertCompletedRow(dataSource, winner.context().runId());
    }

    private static void verifyStaleOwnerAbaSafety(DataSource dataSource) throws Exception {
        for (int iteration = 0; iteration < 5; iteration++) {
            String key = "aba-key-" + iteration;
            JdbcDuplicateActionPolicy ownerAPolicy = JdbcDuplicateActionPolicy.create(dataSource);
            JdbcDuplicateActionPolicy ownerBPolicy = JdbcDuplicateActionPolicy.create(dataSource);
            ActionProposal proposalA = proposal("aba-proposal-a-" + iteration, key);
            ActionProposal proposalB = proposal("aba-proposal-b-" + iteration, key);
            ExecutionContext ownerA = context("aba-run-a-" + iteration);
            ExecutionContext ownerB = context("aba-run-b-" + iteration);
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

            assertThat(((DuplicateActionDecision) results.getFirst()).type())
                    .isEqualTo(DuplicateActionDecisionType.ACCEPT);
            assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                            proposal("aba-proposal-c-" + iteration, key),
                            context("aba-run-c-" + iteration)).type())
                    .isEqualTo(DuplicateActionDecisionType.REJECT);
            ownerBPolicy.complete(proposalB, ownerB, ownerBResult);
            ownerAPolicy.complete(proposalA, ownerA, staleResult);
            assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                            proposal("aba-proposal-d-" + iteration, key),
                            context("aba-run-d-" + iteration))
                    .existingResult()).isEqualTo(ownerBResult);
        }
    }

    private static void verifyFullPipelineRace(DataSource dataSource) throws Exception {
        for (int iteration = 0; iteration < 5; iteration++) {
            int currentIteration = iteration;
            String key = "pipeline-key-" + currentIteration;
            String completingRunId = "pipeline-run-a-" + currentIteration;
            String competingRunId = "pipeline-run-b-" + currentIteration;
            AtomicInteger sideEffects = new AtomicInteger();
            ActionExecutionResult canonicalResult = ActionExecutionResult.succeeded(
                    Map.of("result", "canonical", "iteration", currentIteration));
            SynchronousActionExecutor executor = executor(sideEffects, canonicalResult);
            TransitionCoordinator coordinator = new TransitionCoordinator();
            DefaultActionRuntime firstRuntime = runtime(
                    executor,
                    new CoordinatedPolicy(
                            JdbcDuplicateActionPolicy.create(dataSource),
                            coordinator,
                            completingRunId,
                            competingRunId));
            DefaultActionRuntime secondRuntime = runtime(
                    executor,
                    new CoordinatedPolicy(
                            JdbcDuplicateActionPolicy.create(dataSource),
                            coordinator,
                            completingRunId,
                            competingRunId));
            ExecutorService threads = Executors.newFixedThreadPool(2);
            try {
                Future<ActionExecutionResult> first = threads.submit(() -> firstRuntime.handle(
                        proposal("pipeline-proposal-a-" + currentIteration, key),
                        context(completingRunId)));
                assertThat(coordinator.completionReady.await(10, TimeUnit.SECONDS)).isTrue();

                Future<ActionExecutionResult> competing = threads.submit(() -> secondRuntime.handle(
                        proposal("pipeline-proposal-b-" + currentIteration, key),
                        context(competingRunId)));
                assertThat(coordinator.competingReserveReady.await(10, TimeUnit.SECONDS)).isTrue();
                coordinator.transitionStart.countDown();

                ActionExecutionResult firstResult = first.get(10, TimeUnit.SECONDS);
                ActionExecutionResult competingResult = competing.get(10, TimeUnit.SECONDS);
                ActionExecutionResult laterResult = firstRuntime.handle(
                        proposal("pipeline-proposal-c-" + currentIteration, key),
                        context("pipeline-run-c-" + currentIteration));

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

    private static ActionProposal proposal(String proposalId, String idempotencyKey) {
        return ActionProposal.builder("maintenance.run")
                .proposalId(proposalId)
                .requestChannel(ActionRequestChannel.INTERNAL)
                .proposerType(ActionProposerType.SERVICE)
                .requesterId("maintenance-service")
                .idempotencyKey(idempotencyKey)
                .build();
    }

    private static ExecutionContext context(String runId) {
        return new ExecutionContext("tenant-1", "service-1", runId, runId + "-trace", Map.of());
    }

    private static void applyResource(DataSource dataSource, String resource) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            String schema = new String(
                    JdbcDuplicateActionPolicyNativeDatabaseTest.class.getClassLoader()
                            .getResourceAsStream(resource)
                            .readAllBytes(),
                    StandardCharsets.UTF_8);
            for (String sql : schema.split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
        } catch (IOException | SQLException exception) {
            throw new IllegalStateException("Failed to apply native duplicate schema " + resource, exception);
        }
    }

    private static void assertCompletedRow(DataSource dataSource, String ownerRunId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT state, version, result_status
                     FROM action_duplicate
                     WHERE owner_run_id = ?
                     """)) {
            statement.setString(1, ownerRunId);
            try (var resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getString("state")).isEqualTo("COMPLETED");
                assertThat(resultSet.getLong("version")).isEqualTo(1L);
                assertThat(resultSet.getString("result_status")).isEqualTo("SUCCEEDED");
                assertThat(resultSet.next()).isFalse();
            }
        }
    }

    private static <T> List<T> runConcurrently(List<? extends Callable<? extends T>> tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        CyclicBarrier start = new CyclicBarrier(tasks.size());
        List<Future<? extends T>> futures = new ArrayList<>();
        try {
            for (Callable<? extends T> task : tasks) {
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<? extends T> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            return List.copyOf(results);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private record ReservationOutcome(
            ActionProposal proposal,
            ExecutionContext context,
            DuplicateActionDecisionType type) {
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
                if (!coordinator.transitionStart.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to race native JDBC duplicate transitions");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while racing native JDBC duplicate transitions", exception);
            }
        }
    }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String requestedUsername, String requestedPassword) throws SQLException {
            return DriverManager.getConnection(url, requestedUsername, requestedPassword);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("No parent logger");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            throw new SQLException("Not a wrapper for " + iface.getName());
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return iface.isInstance(this);
        }
    }
}
