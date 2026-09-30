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
import io.github.flowerjvm.flower.action.runtime.approval.ApprovalDecision;
import io.github.flowerjvm.flower.action.runtime.audit.AuditEvent;
import io.github.flowerjvm.flower.action.runtime.audit.AuditEventType;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecision;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionPolicy;
import io.github.flowerjvm.flower.action.runtime.duplicate.InMemoryDuplicateActionPolicy;
import io.github.flowerjvm.flower.action.runtime.policy.PolicyDecision;
import io.github.flowerjvm.flower.action.runtime.run.ActionRun;
import io.github.flowerjvm.flower.action.runtime.run.ActionRunStatus;
import io.github.flowerjvm.flower.action.runtime.run.InMemoryRunStore;
import io.github.flowerjvm.flower.action.runtime.run.RunStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ActionCompletionSafetyTest {
    @ParameterizedTest
    @EnumSource(Observation.class)
    void asyncCompletionObservationFailureCachesSuccessWithoutReplay(Observation observation) {
        assertObservationFailurePreservesSuccess(Mode.ASYNC, observation);
    }

    @ParameterizedTest
    @EnumSource(Observation.class)
    void deferredCompletionObservationFailureCachesSuccessWithoutReplay(Observation observation) {
        assertObservationFailurePreservesSuccess(Mode.DEFERRED, observation);
    }

    @ParameterizedTest
    @EnumSource(Observation.class)
    void synchronousCompletionObservationFailureStillFinalizesDuplicate(Observation observation) {
        assertObservationFailurePreservesSuccess(Mode.SYNCHRONOUS, observation);
    }

    @ParameterizedTest
    @EnumSource(Observation.class)
    void alreadyCompletedAsyncObservationFailureIsNotAnAsyncExecutionFailure(Observation observation) {
        assertObservationFailurePreservesSuccess(Mode.IMMEDIATE_ASYNC, observation);
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"ASYNC", "DEFERRED"})
    void terminalSaveFailureRequiresManualReviewAndRetainsReservation(Mode mode) {
        Fixture fixture = new Fixture(mode);
        fixture.start();
        fixture.store.failure = SaveFailure.BEFORE_COMMIT;

        ActionExecutionResult result = fixture.finish();
        ActionRun stored = fixture.stored();

        assertThat(result.code()).isEqualTo("ACTION_RUNTIME_FAILED");
        assertThat(result.retryDisposition()).isEqualTo(RetryDisposition.MANUAL_REVIEW);
        assertThat(stored.status()).isEqualTo(ActionRunStatus.RUNTIME_FAILED);
        assertThat(stored.result()).isEqualTo(result);
        assertThat(stored.result().status()).isEqualTo(ActionExecutionStatus.FAILED);
        assertThat(fixture.retry().code()).isEqualTo("DUPLICATE_ACTION");
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.duplicates.releases).isZero();
        assertThat(fixture.duplicates.completions).isZero();
    }

    @Test
    void uncertainSaveAcknowledgementDoesNotOverwriteCommittedSuccessOrReleaseReservation() {
        Fixture fixture = new Fixture(Mode.DEFERRED);
        fixture.start();
        fixture.store.failure = SaveFailure.AFTER_COMMIT;

        ActionExecutionResult result = fixture.finish();

        assertThat(result.retryDisposition()).isEqualTo(RetryDisposition.MANUAL_REVIEW);
        assertThat(fixture.stored().status()).isEqualTo(ActionRunStatus.SUCCEEDED);
        assertThat(fixture.stored().result()).isEqualTo(fixture.businessResult);
        assertThat(fixture.runtime.complete("run-original", fixture.attemptToken,
                ActionExecutionResult.failed("late failure"))).isEqualTo(fixture.businessResult);
        assertThat(fixture.retry().code()).isEqualTo("DUPLICATE_ACTION");
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.duplicates.releases).isZero();
    }

    @Test
    void unavailableStoreRetainsReservationAndAllowsSameAttemptCompletionRedelivery() {
        Fixture fixture = new Fixture(Mode.DEFERRED);
        fixture.start();
        fixture.store.failure = SaveFailure.UNAVAILABLE;

        ActionExecutionResult failed = fixture.finish();

        assertThat(failed.code()).isEqualTo("ACTION_RUNTIME_FAILED");
        assertThat(failed.retryDisposition()).isEqualTo(RetryDisposition.MANUAL_REVIEW);
        assertThat(fixture.stored().status()).isEqualTo(ActionRunStatus.WAITING_EXTERNAL);
        fixture.store.failure = SaveFailure.NONE;
        assertThat(fixture.retry().code()).isEqualTo("DUPLICATE_ACTION");
        assertThat(fixture.runtime.complete("run-original", fixture.attemptToken,
                fixture.businessResult)).isEqualTo(fixture.businessResult);
        assertThat(fixture.retry()).isEqualTo(fixture.businessResult);
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.duplicates.releases).isZero();
    }

    @Test
    void duplicateFinalizationFailureKeepsCommittedSuccessAndBlocksReplay() {
        Fixture fixture = new Fixture(Mode.DEFERRED);
        fixture.start();
        fixture.duplicates.failCompletion = true;

        assertThat(fixture.finish()).isEqualTo(fixture.businessResult);
        assertThat(fixture.stored().status()).isEqualTo(ActionRunStatus.SUCCEEDED);
        assertThat(fixture.stored().failureReason()).contains("duplicate completion unavailable");
        assertThat(fixture.retry().code()).isEqualTo("DUPLICATE_ACTION");
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.duplicates.completions).isEqualTo(1);
        assertThat(fixture.duplicates.releases).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"ASYNC", "DEFERRED"})
    void cancellationAuditFailureDoesNotReleaseAnAlreadyDispatchedAction(Mode mode) {
        Fixture fixture = new Fixture(mode);
        fixture.failedAuditEvent = AuditEventType.ACTION_EXECUTION_CANCELLED;
        fixture.start();

        ActionExecutionResult cancelled = fixture.runtime.cancel("run-original", "operator cancelled");

        assertThat(cancelled.status()).isEqualTo(ActionExecutionStatus.CANCELLED);
        assertThat(fixture.retry()).isEqualTo(cancelled);
        assertThat(fixture.runtime.complete("run-original", fixture.attemptToken,
                fixture.businessResult)).isEqualTo(cancelled);
        assertThat(fixture.stored().status()).isEqualTo(ActionRunStatus.CANCELLED);
        assertThat(fixture.duplicates.releases).isZero();
        assertThat(fixture.executions).hasValue(1);
    }

    @Test
    void committedBusinessFailureRetainsItsExplicitRetryDispositionAfterAuditFailure() {
        Fixture fixture = new Fixture(Mode.DEFERRED);
        fixture.businessResult = ActionExecutionResult.retryableFailure("QUEUE_BUSY", "queue busy");
        fixture.failedAuditEvent = AuditEventType.ACTION_EXECUTION_FAILED;
        fixture.start();

        assertThat(fixture.finish()).isEqualTo(fixture.businessResult);
        assertThat(fixture.retry()).isEqualTo(fixture.businessResult);
        assertThat(fixture.stored().status()).isEqualTo(ActionRunStatus.FAILED);
        assertThat(fixture.stored().result().retryDisposition()).isEqualTo(RetryDisposition.AFTER_BACKOFF);
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.duplicates.releases).isZero();
    }

    @Test
    void approvalResumeFailureBeforeDispatchStillReleasesItsReservation() {
        Fixture fixture = new Fixture(Mode.DEFERRED);
        fixture.policy = PolicyDecision.requireApproval("operator approval");
        ActionExecutionResult waiting = fixture.start();
        fixture.failPreDispatchTrace = true;

        ActionExecutionResult failed = fixture.runtime.resume("run-original",
                ApprovalDecision.approved((String) waiting.output().get("approvalId"), "operator"));

        assertThat(failed.code()).isEqualTo("ACTION_RUNTIME_FAILED");
        assertThat(fixture.executions).hasValue(0);
        assertThat(fixture.duplicates.releases).isEqualTo(1);
        fixture.policy = PolicyDecision.allow();
        assertThat(fixture.retry().status()).isEqualTo(ActionExecutionStatus.ACCEPTED);
        assertThat(fixture.executions).hasValue(1);
    }

    @Test
    void synchronousTerminalSaveFailureIsNotReportedAsSuccess() {
        Fixture fixture = new Fixture(Mode.SYNCHRONOUS);
        fixture.store.failure = SaveFailure.BEFORE_COMMIT;

        ActionExecutionResult result = fixture.start();

        assertThat(result.code()).isEqualTo("ACTION_RUNTIME_FAILED");
        assertThat(result.retryDisposition()).isEqualTo(RetryDisposition.MANUAL_REVIEW);
        assertThat(fixture.stored().status()).isEqualTo(ActionRunStatus.RUNTIME_FAILED);
        assertThat(fixture.stored().result()).isEqualTo(result);
        assertThat(fixture.retry().code()).isEqualTo("DUPLICATE_ACTION");
        assertThat(fixture.executions).hasValue(1);
    }

    private static void assertObservationFailurePreservesSuccess(Mode mode, Observation observation) {
        Fixture fixture = new Fixture(mode);
        if (observation == Observation.AUDIT) {
            fixture.failedAuditEvent = AuditEventType.ACTION_EXECUTION_COMPLETED;
        } else {
            fixture.failedTraceEvent = AuditEventType.ACTION_EXECUTION_COMPLETED;
        }
        ActionExecutionResult initial = fixture.start();
        if (mode == Mode.ASYNC || mode == Mode.DEFERRED) {
            assertThat(initial.status()).isEqualTo(ActionExecutionStatus.ACCEPTED);
            assertThat(fixture.finish()).isEqualTo(fixture.businessResult);
        } else {
            assertThat(initial).isEqualTo(fixture.businessResult);
        }

        ActionRun completed = fixture.stored();
        assertThat(completed.status()).isEqualTo(ActionRunStatus.SUCCEEDED);
        assertThat(completed.result()).isEqualTo(fixture.businessResult);
        assertThat(completed.failureReason()).contains("terminal " + observation.name().toLowerCase(Locale.ROOT));
        assertThat(fixture.auditEvents).anySatisfy(event -> {
            assertThat(event.type()).isEqualTo(AuditEventType.ACTION_RUNTIME_FAILED);
            assertThat(event.payload()).containsEntry("message",
                    "terminal " + observation.name().toLowerCase(Locale.ROOT) + " unavailable");
        });
        assertThat(fixture.retry()).isEqualTo(fixture.businessResult);
        assertThat(fixture.runtime.complete("run-original", fixture.attemptToken,
                ActionExecutionResult.failed("late failure"))).isEqualTo(fixture.businessResult);
        assertThat(fixture.stored()).isEqualTo(completed);
        assertThat(fixture.executions).hasValue(1);
        assertThat(fixture.duplicates.releases).isZero();
        assertThat(fixture.duplicates.completions).isEqualTo(1);
    }

    private enum Mode { SYNCHRONOUS, ASYNC, IMMEDIATE_ASYNC, DEFERRED }

    private enum Observation { AUDIT, TRACE }

    private enum SaveFailure { NONE, BEFORE_COMMIT, AFTER_COMMIT, UNAVAILABLE }

    private static final class Fixture {
        private final Mode mode;
        private final AtomicInteger executions = new AtomicInteger();
        private final CompletableFuture<ActionExecutionResult> future = new CompletableFuture<>();
        private final FaultInjectingRunStore store = new FaultInjectingRunStore();
        private final TrackingDuplicatePolicy duplicates = new TrackingDuplicatePolicy();
        private final List<AuditEvent> auditEvents = new ArrayList<>();
        private final DefaultActionRuntime runtime;
        private ActionExecutionResult businessResult = ActionExecutionResult.succeeded(Map.of("operation", "done"));
        private PolicyDecision policy = PolicyDecision.allow();
        private AuditEventType failedAuditEvent;
        private AuditEventType failedTraceEvent;
        private boolean failPreDispatchTrace;
        private String attemptToken;
        private int retryIds;

        private Fixture(Mode mode) {
            this.mode = mode;
            runtime = new DefaultActionRuntime(new InMemoryActionRegistry(List.of(executor())), null,
                    (proposal, definition, context) -> policy, null, duplicates,
                    event -> {
                        auditEvents.add(event);
                        if (event.type() == failedAuditEvent) {
                            throw new IllegalStateException("terminal audit unavailable");
                        }
                    },
                    event -> {
                        if (failPreDispatchTrace && event.type() == AuditEventType.PRE_EXECUTION_CHECKED) {
                            failPreDispatchTrace = false;
                            throw new IllegalStateException("pre-dispatch trace unavailable");
                        }
                        if (event.type() == failedTraceEvent) {
                            throw new IllegalStateException("terminal trace unavailable");
                        }
                    }, store);
        }

        private ActionExecutionResult start() {
            ActionExecutionResult result = runtime.handle(proposal(), context("run-original"));
            attemptToken = stored().attemptToken();
            return result;
        }

        private ActionExecutionResult finish() {
            if (mode == Mode.ASYNC) {
                assertThat(future.complete(businessResult)).isTrue();
                return stored().result();
            }
            return runtime.complete("run-original", attemptToken, businessResult);
        }

        private ActionExecutionResult retry() {
            return runtime.handle(proposal(), context("run-retry-" + ++retryIds));
        }

        private ActionRun stored() {
            return store.find("run-original").orElseThrow();
        }

        private ActionExecutor executor() {
            if (mode == Mode.SYNCHRONOUS) {
                return new SynchronousActionExecutor() {
                    public ActionDefinition definition() { return actionDefinition(); }
                    public ActionExecutionResult execute(ActionExecutionContext context) {
                        executions.incrementAndGet();
                        return businessResult;
                    }
                };
            }
            if (mode == Mode.ASYNC || mode == Mode.IMMEDIATE_ASYNC) {
                return new AsyncActionExecutor() {
                    public ActionDefinition definition() { return actionDefinition(); }
                    public CompletionStage<ActionExecutionResult> executeAsync(ActionExecutionContext context) {
                        executions.incrementAndGet();
                        return mode == Mode.IMMEDIATE_ASYNC
                                ? CompletableFuture.completedFuture(businessResult) : future;
                    }
                };
            }
            return new DeferredActionExecutor() {
                public ActionDefinition definition() { return actionDefinition(); }
                public ActionDispatch.Awaiting dispatchDeferred(ActionExecutionContext context) {
                    executions.incrementAndGet();
                    return ActionDispatch.awaiting("operation-1", null, Map.of());
                }
            };
        }
    }

    private static final class TrackingDuplicatePolicy implements DuplicateActionPolicy {
        private final InMemoryDuplicateActionPolicy delegate = new InMemoryDuplicateActionPolicy();
        private int releases;
        private int completions;
        private boolean failCompletion;

        public DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context) {
            return delegate.reserve(proposal, context);
        }

        public void complete(ActionProposal proposal, ExecutionContext context, ActionExecutionResult result) {
            completions++;
            if (failCompletion) {
                throw new IllegalStateException("duplicate completion unavailable");
            }
            delegate.complete(proposal, context, result);
        }

        public void release(ActionProposal proposal, ExecutionContext context, Throwable cause) {
            releases++;
            delegate.release(proposal, context, cause);
        }
    }

    private static final class FaultInjectingRunStore implements RunStore {
        private final InMemoryRunStore delegate = new InMemoryRunStore();
        private SaveFailure failure = SaveFailure.NONE;

        public ActionRun create(ActionRun run) { return delegate.create(run); }
        public Optional<ActionRun> find(String runId) { return delegate.find(runId); }
        public List<ActionRun> findResumable(String tenantId) { return delegate.findResumable(tenantId); }

        public boolean compareAndSet(ActionRun expected, ActionRun updated) {
            if (failure == SaveFailure.UNAVAILABLE) {
                throw new IllegalStateException("run store unavailable");
            }
            if (updated.status() == ActionRunStatus.SUCCEEDED && failure != SaveFailure.NONE) {
                SaveFailure injected = failure;
                failure = SaveFailure.NONE;
                if (injected == SaveFailure.AFTER_COMMIT) {
                    assertThat(delegate.compareAndSet(expected, updated)).isTrue();
                }
                throw new IllegalStateException("terminal save unavailable");
            }
            return delegate.compareAndSet(expected, updated);
        }
    }

    private static ActionProposal proposal() {
        return new ActionProposal("proposal-1", "maintenance.run", ActionRequestChannel.COMMAND,
                ActionProposerType.USER, "user-1", "maintenance", 1.0d, Map.of(), "same-key", Map.of());
    }

    private static ExecutionContext context(String runId) {
        return new ExecutionContext("tenant-1", "user-1", runId, "trace-1", Map.of());
    }

    private static ActionDefinition actionDefinition() {
        return new ActionDefinition("maintenance.run", "Run maintenance", "", ActionEffect.WRITE,
                ActionRiskLevel.MEDIUM, Set.of(ActionRequestChannel.COMMAND), Set.of(ActionProposerType.USER),
                Set.of(), false, false, true, "", "", Map.of());
    }
}
