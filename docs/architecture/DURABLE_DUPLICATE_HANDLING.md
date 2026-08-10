# Durable Duplicate Handling

This note describes the durable idempotency reservation implemented by
`JdbcDuplicateActionPolicy`.

## Responsibility

`ActionRun` and duplicate state answer different questions:

```text
ActionRun         one governed request's lifecycle, decision, attempt, and result
action_duplicate  who owns one logical-operation reservation and its first result
domain store      whether the business side effect actually committed
```

`ActionRun` remains the runtime lifecycle source of truth. The duplicate table
does not replace recovery, audit, approval, or domain reconciliation.

## Scope and visibility

The policy always includes:

```text
tenantId + actionId + idempotencyKey
```

The default visibility value is empty, meaning a completed result is shareable
after the current request independently passes validation and policy. When that
result is principal-restricted or resource-bound, configure a
`DuplicateVisibilityScopeResolver` with a stable value derived from trusted host
context. Request payloads, AI output, and unverified callback data are not trusted
visibility authorities.

The database key is a SHA-256 digest of length-prefixed scope components. The
mandatory components and a separate visibility digest are stored and checked on
read. A digest mismatch fails closed instead of returning a potentially unrelated
result. The raw added visibility value is not persisted.

## Owner-aware state machine

```text
absent
  -- unique INSERT by run A --> RUNNING(owner=A)

RUNNING(owner=A)
  -- reserve by anyone ------> REJECT
  -- complete by A ----------> COMPLETED(first terminal result)
  -- release by A -----------> absent
  -- complete/release by B ---> no change

COMPLETED(result)
  -- reserve ----------------> RETURN_EXISTING(result)
  -- complete/release --------> no change
```

`complete` and `release` include `scope + owner_run_id + RUNNING` in one SQL
predicate. This prevents a delayed owner A operation from changing a later owner
B reservation (the ABA case). A repeated reserve by owner A is also rejected;
returning another `ACCEPT` would authorize a second dispatch.

Release is for a known pre-dispatch failure. Approval waiting keeps the original
reservation. Once execution may have started, the runtime does not infer that a
failure is safe to release.

## Failure and retry meaning

The first terminal result is canonical even when it is `FAILED` with
`RetryDisposition.AFTER_BACKOFF`. A retry disposition tells a caller that a later
explicit action attempt may be meaningful. It is not permission for the duplicate
policy to erase terminal truth or automatically execute the same logical request.

An explicit action-execution retry design can later create a new attempt with its
own authorization and audit semantics. AI harness retry, agent-turn retry, and
action execution retry remain separate concepts.

## No automatic lease or TTL takeover

The table records timestamps for observation, but `JdbcDuplicateActionPolicy`
does not steal an old `RUNNING` reservation. A process timeout or old row cannot
prove that an external side effect stopped. Automatic takeover could therefore
execute the business action twice.

Hosts should reconcile the matching `ActionRun` and domain state. An uncertain
effect remains a manual-review case until a trusted recovery procedure proves it
safe to complete or release.

## Schema

Fresh resources:

```text
db/action_duplicate/h2.sql
db/action_duplicate/postgresql.sql
db/action_duplicate/mysql.sql
```

Additive copies for existing host migration sequences:

```text
db/action_duplicate/migration/h2-add-action-duplicate.sql
db/action_duplicate/migration/postgresql-add-action-duplicate.sql
db/action_duplicate/migration/mysql-add-action-duplicate.sql
```

Hosts choose their own Flyway/Liquibase version number and deployment order.
Schema resources are not applied automatically.

## Verification boundary

Automated H2 tests use separate JDBC connections and policy/runtime objects to
prove:

- one accepted reservation under concurrent insert contention;
- restart-visible completed results;
- stable first terminal result;
- owner-aware release and stale completion/release ABA safety;
- a full runtime-pipeline reserve-versus-complete race with one registered
  executor invocation and one measured domain side effect;
- denied-principal policy evaluation before cached-result lookup;
- resource-bound visibility separation.

The same contract is also exercised against pinned native PostgreSQL and MySQL
containers by `JdbcDuplicateActionPolicyNativeDatabaseTest`. Run it with the
`native-database-tests` Maven profile. The profile is intentionally opt-in so a
normal build does not require Docker; a skipped native class is not release
evidence.

```powershell
mvn -B -ntp -Pnative-database-tests `
    -pl flower-action-runtime-persistence-jdbc -am `
    "-Dtest=JdbcDuplicateActionPolicyNativeDatabaseTest" `
    "-Dsurefire.failIfNoSpecifiedTests=false" test
```
