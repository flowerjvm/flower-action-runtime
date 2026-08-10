# flower-action-runtime-persistence-jdbc

JDBC persistence for controlled `ActionRun` lifecycle state and shared duplicate
reservations.

The module contains two independent components:

- `JdbcRunStore` persists `ActionRun` and applies versioned compare-and-set.
- `JdbcDuplicateActionPolicy` coordinates idempotency reservations across JVMs
  and restarts through a separate `action_duplicate` table.

## Schema installation

The host owns schema migration. Apply only the resources for the database and
features it uses:

```text
db/action_run/h2.sql
db/action_run/postgresql.sql
db/action_run/mysql.sql

db/action_duplicate/h2.sql
db/action_duplicate/postgresql.sql
db/action_duplicate/mysql.sql
```

For an existing installation, the additive duplicate-table resources are also
available under `db/action_duplicate/migration/*-add-action-duplicate.sql` so a
host can copy the matching SQL into its Flyway or Liquibase sequence. Do not
edit a migration already applied by the host.

## Use

Tenant-wide result visibility:

```java
DuplicateActionPolicy duplicates = JdbcDuplicateActionPolicy.create(dataSource);
```

Resource-bound visibility from host-verified execution context:

```java
DuplicateActionPolicy duplicates = JdbcDuplicateActionPolicy.create(
        dataSource,
        (proposal, context) -> (String) context.metadata().get("resource.id"));
```

The resolver adds a visibility boundary; it cannot replace tenant, action id,
or idempotency key. Its value must be deterministic across retries and restarts.
The policy stores only a digest of that added visibility value.

## Safety semantics

- A unique insert creates one `RUNNING` reservation owned by `runId`.
- Any reserve while that row is `RUNNING`, including the same owner, is rejected.
- Only the current owner can complete or release the reservation.
- Completion stores the first terminal result; delayed or repeated completion
  cannot overwrite it.
- Every terminal result is retained. `AFTER_BACKOFF` and other retry dispositions
  do not automatically re-execute the same logical request.
- There is no TTL-based takeover of `RUNNING`. Age does not prove that an earlier
  side effect stopped.

`ActionRun` remains lifecycle truth. `action_duplicate` is only the durable
reservation/result index. The two records and an external side effect are not
one transaction, so hosts still need idempotent domain operations, reconciliation,
and manual-review handling for uncertain execution windows.

H2 is covered by the default persistence and multi-connection race tests. Native
PostgreSQL and MySQL verification is opt-in because it requires Docker:

```powershell
mvn -B -ntp -Pnative-database-tests `
    -pl flower-action-runtime-persistence-jdbc -am `
    "-Dtest=JdbcDuplicateActionPolicyNativeDatabaseTest" `
    "-Dsurefire.failIfNoSpecifiedTests=false" test
```

The native suite currently pins `postgres:17.10-alpine` and `mysql:8.4.6`. For
both databases it applies the fresh schema and additive migration, creates real
connection contention, reconstructs the policy after completion, exercises
stale-owner ABA operations, and races two complete Runtime pipelines while
counting registered-executor side effects. The ordinary build compiles this
suite but skips its two container tests unless the profile is enabled.
