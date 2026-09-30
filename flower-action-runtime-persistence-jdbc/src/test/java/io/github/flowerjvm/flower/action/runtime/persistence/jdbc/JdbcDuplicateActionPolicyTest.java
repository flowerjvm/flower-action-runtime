package io.github.flowerjvm.flower.action.runtime.persistence.jdbc;

import io.github.flowerjvm.flower.action.runtime.ActionExecutionResult;
import io.github.flowerjvm.flower.action.runtime.ActionExecutionStatus;
import io.github.flowerjvm.flower.action.runtime.ActionProposerType;
import io.github.flowerjvm.flower.action.runtime.ActionProposal;
import io.github.flowerjvm.flower.action.runtime.ActionRequestChannel;
import io.github.flowerjvm.flower.action.runtime.DefaultActionRuntime;
import io.github.flowerjvm.flower.action.runtime.ExecutionContext;
import io.github.flowerjvm.flower.action.runtime.action.ActionDefinition;
import io.github.flowerjvm.flower.action.runtime.action.ActionDispatch;
import io.github.flowerjvm.flower.action.runtime.action.ActionEffect;
import io.github.flowerjvm.flower.action.runtime.action.ActionExecutionContext;
import io.github.flowerjvm.flower.action.runtime.action.ActionRiskLevel;
import io.github.flowerjvm.flower.action.runtime.action.DeferredActionExecutor;
import io.github.flowerjvm.flower.action.runtime.action.InMemoryActionRegistry;
import io.github.flowerjvm.flower.action.runtime.action.SynchronousActionExecutor;
import io.github.flowerjvm.flower.action.runtime.audit.AuditEventType;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecisionType;
import io.github.flowerjvm.flower.action.runtime.policy.PolicyDecision;
import io.github.flowerjvm.flower.action.runtime.policy.PolicyGate;
import io.github.flowerjvm.flower.action.runtime.run.ActionRun;
import io.github.flowerjvm.flower.action.runtime.run.ActionRunStatus;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcDuplicateActionPolicyTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deferredObservationFailureCachesSuccessAcrossRuntimeInstances(boolean failTrace) {
        DataSource dataSource = dataSource();
        applyResource(dataSource, "db/action_run/h2.sql");
        AtomicInteger sideEffects = new AtomicInteger();
        ActionExecutionResult success = ActionExecutionResult.succeeded(Map.of("result", "canonical"));
        ActionDefinition definition = executor(sideEffects, success).definition();
        DeferredActionExecutor deferred = new DeferredActionExecutor() {
            @Override
            public ActionDefinition definition() {
                return definition;
            }

            @Override
            public ActionDispatch.Awaiting dispatchDeferred(ActionExecutionContext context) {
                sideEffects.incrementAndGet();
                return ActionDispatch.awaiting("operation-1", null, Map.of());
            }
        };
        InMemoryActionRegistry registry = new InMemoryActionRegistry(List.of(deferred));
        JdbcRunStore store = JdbcRunStore.create(dataSource);
        DefaultActionRuntime initiating = new DefaultActionRuntime(registry, null, PolicyGate.allowAll(), null,
                JdbcDuplicateActionPolicy.create(dataSource), null, null, store);
        initiating.handle(proposal("proposal-a", "maintenance.run", "shared-key"),
                context("tenant-1", "user-1", "run-a", Map.of()));
        ActionRun waiting = store.find("run-a").orElseThrow();
        DefaultActionRuntime completing = new DefaultActionRuntime(registry, null, PolicyGate.allowAll(), null,
                JdbcDuplicateActionPolicy.create(dataSource),
                event -> {
                    if (!failTrace && event.type() == AuditEventType.ACTION_EXECUTION_COMPLETED) {
                        throw new IllegalStateException("terminal audit unavailable");
                    }
                },
                event -> {
                    if (failTrace && event.type() == AuditEventType.ACTION_EXECUTION_COMPLETED) {
                        throw new IllegalStateException("terminal trace unavailable");
                    }
                }, JdbcRunStore.create(dataSource));

        assertThat(completing.complete("run-a", waiting.attemptToken(), success)).isEqualTo(success);
        ActionRun completed = store.find("run-a").orElseThrow();
        assertThat(completed.status()).isEqualTo(ActionRunStatus.SUCCEEDED);
        assertThat(completed.result()).isEqualTo(success);
        assertThat(completed.failureReason()).contains(failTrace ? "terminal trace" : "terminal audit");

        DefaultActionRuntime restarted = new DefaultActionRuntime(registry, null, PolicyGate.allowAll(), null,
                JdbcDuplicateActionPolicy.create(dataSource), null, null, JdbcRunStore.create(dataSource));
        assertThat(restarted.handle(proposal("proposal-b", "maintenance.run", "shared-key"),
                context("tenant-1", "user-1", "run-b", Map.of()))).isEqualTo(success);
        assertThat(restarted.complete("run-a", waiting.attemptToken(),
                ActionExecutionResult.failed("late failure"))).isEqualTo(success);
        assertThat(store.find("run-a")).contains(completed);
        assertThat(sideEffects).hasValue(1);
    }

    @Test
    void completedResultSurvivesPolicyRestartAndFirstTerminalTruthWins() {
        DataSource dataSource = dataSource();
        JdbcDuplicateActionPolicy firstProcess = JdbcDuplicateActionPolicy.create(dataSource);
        ActionProposal firstProposal = proposal("proposal-a", "maintenance.run", "shared-key");
        ExecutionContext firstOwner = context("tenant-1", "user-1", "run-a", Map.of());
        ActionExecutionResult firstResult = ActionExecutionResult.succeeded(Map.of("result", "first"));

        assertThat(firstProcess.reserve(firstProposal, firstOwner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(firstProcess.reserve(firstProposal, firstOwner).type())
                .isEqualTo(DuplicateActionDecisionType.REJECT);
        firstProcess.complete(firstProposal, firstOwner, firstResult);
        firstProcess.complete(
                firstProposal,
                firstOwner,
                ActionExecutionResult.succeeded(Map.of("result", "later")));

        JdbcDuplicateActionPolicy restartedProcess = JdbcDuplicateActionPolicy.create(dataSource);
        assertThat(restartedProcess.reserve(
                        proposal("proposal-b", "maintenance.run", "shared-key"),
                        context("tenant-1", "user-1", "run-b", Map.of()))
                .existingResult()).isEqualTo(firstResult);
    }

    @Test
    void sameIdempotencyKeyIsIndependentAcrossTenantsAndActions() {
        JdbcDuplicateActionPolicy policy = JdbcDuplicateActionPolicy.create(dataSource());

        assertThat(policy.reserve(
                        proposal("proposal-a", "maintenance.run", "shared-key"),
                        context("tenant-a", "user-1", "run-a", Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(
                        proposal("proposal-b", "maintenance.run", "shared-key"),
                        context("tenant-b", "user-1", "run-b", Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThat(policy.reserve(
                        proposal("proposal-c", "maintenance.inspect", "shared-key"),
                        context("tenant-a", "user-1", "run-c", Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    @Test
    void resourceBoundVisibilityDoesNotReturnAnotherResourcesResult() {
        DataSource dataSource = dataSource();
        JdbcDuplicateActionPolicy policy = JdbcDuplicateActionPolicy.create(
                dataSource,
                (proposal, context) -> (String) context.metadata().get("resource.id"));
        ActionProposal resourceAProposal = proposal("proposal-a", "maintenance.run", "shared-key");
        ActionProposal resourceBProposal = proposal("proposal-b", "maintenance.run", "shared-key");
        ExecutionContext resourceAOwner = context(
                "tenant-1", "user-1", "run-a", Map.of("resource.id", "resource-a"));
        ExecutionContext resourceBOwner = context(
                "tenant-1", "user-1", "run-b", Map.of("resource.id", "resource-b"));
        ActionExecutionResult resourceAResult = ActionExecutionResult.succeeded(Map.of("resource", "a"));
        ActionExecutionResult resourceBResult = ActionExecutionResult.succeeded(Map.of("resource", "b"));

        assertThat(policy.reserve(resourceAProposal, resourceAOwner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.complete(resourceAProposal, resourceAOwner, resourceAResult);
        assertThat(policy.reserve(resourceBProposal, resourceBOwner).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.complete(resourceBProposal, resourceBOwner, resourceBResult);

        assertThat(policy.reserve(
                        proposal("proposal-a-retry", "maintenance.run", "shared-key"),
                        context(
                                "tenant-1",
                                "user-1",
                                "run-a-retry",
                                Map.of("resource.id", "resource-a")))
                .existingResult()).isEqualTo(resourceAResult);
        assertThat(policy.reserve(
                        proposal("proposal-b-retry", "maintenance.run", "shared-key"),
                        context(
                                "tenant-1",
                                "user-1",
                                "run-b-retry",
                                Map.of("resource.id", "resource-b")))
                .existingResult()).isEqualTo(resourceBResult);
    }

    @Test
    void onlyCurrentOwnerCanReleaseReservation() {
        JdbcDuplicateActionPolicy policy = JdbcDuplicateActionPolicy.create(dataSource());
        ActionProposal proposal = proposal("proposal-a", "maintenance.run", "shared-key");
        ExecutionContext owner = context("tenant-1", "user-1", "run-a", Map.of());
        ExecutionContext staleOwner = context("tenant-1", "user-1", "run-stale", Map.of());

        assertThat(policy.reserve(proposal, owner).type()).isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.release(proposal, staleOwner, new IllegalStateException("stale"));
        assertThat(policy.reserve(
                        proposal("proposal-b", "maintenance.run", "shared-key"),
                        context("tenant-1", "user-1", "run-b", Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.REJECT);

        policy.release(proposal, owner, new IllegalStateException("known pre-dispatch failure"));
        assertThat(policy.reserve(
                        proposal("proposal-c", "maintenance.run", "shared-key"),
                        context("tenant-1", "user-1", "run-c", Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    @Test
    void retryableFailureRemainsTheCanonicalResultForTheSameLogicalRequest() {
        DataSource dataSource = dataSource();
        JdbcDuplicateActionPolicy policy = JdbcDuplicateActionPolicy.create(dataSource);
        ActionProposal proposal = proposal("proposal-a", "maintenance.run", "shared-key");
        ExecutionContext owner = context("tenant-1", "user-1", "run-a", Map.of());
        ActionExecutionResult failure = ActionExecutionResult.retryableFailure(
                "REMOTE_TEMPORARY_FAILURE",
                "Remote service was temporarily unavailable.");

        assertThat(policy.reserve(proposal, owner).type()).isEqualTo(DuplicateActionDecisionType.ACCEPT);
        policy.complete(proposal, owner, failure);

        assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                        proposal("proposal-b", "maintenance.run", "shared-key"),
                        context("tenant-1", "user-1", "run-b", Map.of()))
                .existingResult()).isEqualTo(failure);
    }

    @Test
    void nonTerminalCompletionIsRejected() {
        JdbcDuplicateActionPolicy policy = JdbcDuplicateActionPolicy.create(dataSource());
        ActionProposal proposal = proposal("proposal-a", "maintenance.run", "shared-key");
        ExecutionContext owner = context("tenant-1", "user-1", "run-a", Map.of());

        assertThat(policy.reserve(proposal, owner).type()).isEqualTo(DuplicateActionDecisionType.ACCEPT);
        assertThatThrownBy(() -> policy.complete(
                        proposal,
                        owner,
                        ActionExecutionResult.accepted("still running", Map.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("terminal");
    }

    @Test
    void deniedPrincipalCannotReceiveAnAuthorizedCachedResult() {
        DataSource dataSource = dataSource();
        AtomicInteger sideEffects = new AtomicInteger();
        ActionExecutionResult secretResult = ActionExecutionResult.succeeded(Map.of("secret", "protected"));
        SynchronousActionExecutor executor = executor(sideEffects, secretResult);
        DefaultActionRuntime runtime = new DefaultActionRuntime(
                new InMemoryActionRegistry(List.of(executor)),
                null,
                (proposal, definition, context) -> "authorized-user".equals(context.userId())
                        ? PolicyDecision.allow()
                        : PolicyDecision.deny("principal is not authorized"),
                null,
                JdbcDuplicateActionPolicy.create(dataSource),
                null,
                null);

        ActionExecutionResult authorized = runtime.handle(
                proposal("proposal-authorized", "maintenance.run", "shared-key"),
                context("tenant-1", "authorized-user", "run-authorized", Map.of()));
        ActionExecutionResult denied = runtime.handle(
                proposal("proposal-denied", "maintenance.run", "shared-key"),
                context("tenant-1", "denied-user", "run-denied", Map.of()));

        assertThat(authorized).isEqualTo(secretResult);
        assertThat(denied.status()).isEqualTo(ActionExecutionStatus.DENIED);
        assertThat(denied.output()).isEmpty();
        assertThat(denied.output()).doesNotContainKey("secret");
        assertThat(sideEffects).hasValue(1);
    }

    @Test
    void additiveMigrationCreatesDuplicateTableForAnExistingJdbcInstall() {
        JdbcDataSource dataSource = rawDataSource();
        applyResource(dataSource, "db/action_run/h2.sql");
        applyResource(dataSource, "db/action_duplicate/migration/h2-add-action-duplicate.sql");

        assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                        proposal("proposal-a", "maintenance.run", "shared-key"),
                        context("tenant-1", "user-1", "run-a", Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    @Test
    void durablePolicyRequiresANonBlankTenantBoundary() {
        JdbcDuplicateActionPolicy policy = JdbcDuplicateActionPolicy.create(dataSource());

        assertThatThrownBy(() -> policy.reserve(
                        proposal("proposal-a", "maintenance.run", "shared-key"),
                        context("", "user-1", "run-a", Map.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenantId");
    }

    @Test
    void postgresAndMysqlScriptsPassH2CompatibilitySmokeChecks() {
        verifyDialectScript("PostgreSQL", "db/action_duplicate/postgresql.sql", "postgres");
        verifyDialectScript("MySQL", "db/action_duplicate/mysql.sql", "mysql");
    }

    private static void verifyDialectScript(String mode, String resource, String runSuffix) {
        JdbcDataSource dataSource = rawDataSource(";MODE=" + mode);
        applyResource(dataSource, resource);
        assertThat(JdbcDuplicateActionPolicy.create(dataSource).reserve(
                        proposal("proposal-" + runSuffix, "maintenance.run", "shared-key"),
                        context("tenant-1", "user-1", "run-" + runSuffix, Map.of())).type())
                .isEqualTo(DuplicateActionDecisionType.ACCEPT);
    }

    private static SynchronousActionExecutor executor(
            AtomicInteger sideEffects,
            ActionExecutionResult result) {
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
                return result;
            }
        };
    }

    private static ActionProposal proposal(String proposalId, String actionId, String idempotencyKey) {
        return ActionProposal.builder(actionId)
                .proposalId(proposalId)
                .requestChannel(ActionRequestChannel.INTERNAL)
                .proposerType(ActionProposerType.SERVICE)
                .requesterId("maintenance-service")
                .idempotencyKey(idempotencyKey)
                .build();
    }

    private static ExecutionContext context(
            String tenantId,
            String userId,
            String runId,
            Map<String, Object> metadata) {
        return new ExecutionContext(tenantId, userId, runId, runId + "-trace", metadata);
    }

    private static DataSource dataSource() {
        JdbcDataSource dataSource = rawDataSource();
        applyResource(dataSource, "db/action_duplicate/h2.sql");
        return dataSource;
    }

    private static JdbcDataSource rawDataSource() {
        return rawDataSource("");
    }

    private static JdbcDataSource rawDataSource(String urlOptions) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(
                "jdbc:h2:mem:" + UUID.randomUUID()
                        + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000"
                        + urlOptions);
        dataSource.setUser("sa");
        dataSource.setPassword("");
        return dataSource;
    }

    private static void applyResource(DataSource dataSource, String resource) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            String schema = new String(
                    JdbcDuplicateActionPolicyTest.class.getClassLoader()
                            .getResourceAsStream(resource)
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
    }
}
