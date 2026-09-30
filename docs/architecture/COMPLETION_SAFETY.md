# Completion Safety

Applies to the `0.3.4-SNAPSHOT` development line. This is a focused safety fix,
not a new execution backend, approval engine, audit durability guarantee, or
exactly-once protocol.

## Separate The Three Outcomes

Keep business execution, Run persistence, and observation delivery distinct:

| Situation | Runtime behavior |
| --- | --- |
| Terminal result saved; AuditSink or TraceSink throws | Keep the stored result, report the recording error best-effort, and continue duplicate finalization. |
| Terminal Run save throws before acknowledgement | Return `ACTION_RUNTIME_FAILED` with `MANUAL_REVIEW`; retain the already-dispatched reservation. Do not claim committed business success. |
| Duplicate finalization throws | Preserve the terminal Run/result and retain the reservation; do not authorize redispatch. |
| Gate fails before dispatch | Existing best-effort release remains available because the executor has not been invoked. |

Completion and cancellation reconstruct execution-started protection from the
original Run's attempt token and execution state. A pending approval with no
attempt remains a pre-dispatch session. This distinction prevents completion
errors from entering pre-dispatch duplicate-release cleanup without making
approval-resume gate failures permanently retain a reservation.

The already-completed Future path only classifies failures from obtaining the
Future's result as async execution failures. Saving or observing that result is
outside that catch boundary, so an observation error cannot overwrite committed
success with `ACTION_ASYNC_EXECUTION_FAILED`.

## Reporting Recording Errors

After a terminal audit/trace error, the business `ActionExecutionResult` is
unchanged. The runtime attempts to put the recording error in the existing
`ActionRun.failureReason` field and emit `ACTION_RUNTIME_FAILED` through the
existing audit/trace channels. The Run's terminal status/result remain the
business truth; `failureReason` can describe a recording/finalization warning
even when the status is `SUCCEEDED`.

These diagnostic writes are best-effort. If the store and observation channels
also fail, delivery of the warning is not guaranteed. This patch does not decide
the broader `auditRequired` contract or make a noop sink durable.

## Uncertain Storage And Retry

A save exception can occur before commit or after commit but before the caller
receives acknowledgement. Existing versioned CAS prevents failure cleanup from
overwriting a terminal result committed by another writer or by an ambiguously
acknowledged save. A conservative caller-facing failure can therefore coexist
with a stored success; hosts must inspect the Run and domain outcome rather than
redispatching the side effect.

If failure cleanup can save a `RUNTIME_FAILED` Run, it stores a matching manual-
review failure result instead of a successful result under a failed status. If
the store is fully unavailable, the Run may remain `WAITING_EXTERNAL`; redelivery
of completion for the same attempt can finish it once storage recovers. Neither
case releases the original reservation.

Run persistence and duplicate finalization are separate commits. A store or
duplicate-store failure can leave a terminal Run with an in-progress duplicate
reservation. This patch blocks replay but does not automatically repair that
state. Hosts must reconcile it using their existing authorized recovery
procedure. There is no age-based reservation takeover or automatic retry.

Actual business failures retain their explicit `RetryDisposition`. Recording
errors do not change an `AFTER_BACKOFF` business failure into automatic release
of the same logical request. Existing duplicate policies and their first-result
semantics remain unchanged.

## Queryable Store Before Generic Dispatch

The pipeline cannot discover a generic executor's mode by invoking `dispatch()`:
the method may already send a command or perform an external side effect.
Therefore async, deferred, and unspecified generic modes must have a store whose
`supportsResumableRuns()` returns true before dispatch starts. The only noop-store
exemption is an explicitly synchronous executor, not an async/deferred executor
that also implements the synchronous interface.

Custom generic executors remain supported with a queryable store, including
those returning `Completed`. Hosts that implement synchronous-only work directly
as `ActionExecutor` and use a noop store must either implement
`SynchronousActionExecutor` or configure a queryable store. No public method
signature or database schema changes.

Queryable means later completion/cancellation can find the Run. It does not mean
restart durability: `InMemoryRunStore` remains supported for same-JVM work;
restart-sensitive and multi-instance integration needs host-selected durable
storage and external idempotency.

## Regression Evidence

Before the source fix, the new `ActionCompletionSafetyTest` and
`ActionExecutorRunStoreTest` ran 29 cases with 19 failures. The failures included
uncached terminal results after observation errors, success reported after a
failed terminal save, cancellation replay, already-completed Future result
downgrading, and generic dispatch with a noop store.

Named coverage after the fix:

- `asyncCompletionObservationFailureCachesSuccessWithoutReplay` and
  `deferredCompletionObservationFailureCachesSuccessWithoutReplay` use the real
  completion entry points, audit/trace fault injection, cached-result retries,
  redelivery, and executor invocation counts.
- Other `ActionCompletionSafetyTest` cases cover synchronous and already-done
  Futures, save failure before/after commit, unavailable storage, duplicate
  finalization failure, cancellation, business retry classification, and
  pre-dispatch approval-resume cleanup.
- `ActionExecutorRunStoreTest` covers typed and generic modes, zero executor
  invocations for noop-store rejection, in-memory completion, and the explicit
  synchronous exemption.
- `reserveRacingWithCompletionAfterAuditFailureStillExecutesTheSideEffectOnce`
  coordinates both requests at the atomic duplicate transitions and proves one
  accepted reservation, one executor invocation, and stable later cached truth.
- `deferredObservationFailureCachesSuccessAcrossRuntimeInstances` exercises
  JDBC Run and duplicate stores against H2 with separate runtime instances and
  both audit and trace faults.
- Existing backend parity, denied-principal, cross-resource visibility, owner-
  aware ABA, and JDBC race tests remain part of the complete reactor. The new
  core maintenance fixtures intentionally use a tenant-shareable result and no
  principal/resource restriction; those visibility dimensions are N/A there.

Run the complete default verification with `mvn -B -ntp clean verify`. H2 coverage
is not native PostgreSQL/MySQL verification; the opt-in native database tests
must still run before making new dialect-specific production claims.
