package io.github.flowerjvm.flower.action.runtime.persistence.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.flowerjvm.flower.action.runtime.ActionExecutionResult;
import io.github.flowerjvm.flower.action.runtime.ActionExecutionStatus;
import io.github.flowerjvm.flower.action.runtime.ActionProposal;
import io.github.flowerjvm.flower.action.runtime.ExecutionContext;
import io.github.flowerjvm.flower.action.runtime.RetryDisposition;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionDecision;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateActionPolicy;
import io.github.flowerjvm.flower.action.runtime.duplicate.DuplicateVisibilityScopeResolver;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Durable, owner-aware duplicate action policy backed by the {@code action_duplicate} table.
 *
 * <p>The mandatory scope is tenant id, action id, and idempotency key. An optional trusted visibility resolver adds
 * principal or resource isolation without replacing those mandatory components. The database primary key is a
 * SHA-256 digest of length-prefixed scope components; the original mandatory components and a separate visibility
 * digest are stored and verified so a digest collision fails closed instead of returning another result.</p>
 *
 * <p>A unique insert is the reservation transition. Completion and release include the owner {@code runId} and
 * running state in their atomic SQL predicate. A repeated reserve by the same owner is rejected, and a stale owner
 * cannot complete or release a newer reservation. Every terminal result is retained as the first terminal truth,
 * regardless of retry disposition.</p>
 *
 * <p>This class intentionally has no time-based takeover. An old {@code RUNNING} row does not prove that the prior
 * side effect stopped. Hosts must reconcile uncertain work before explicitly releasing or replacing it.</p>
 */
public final class JdbcDuplicateActionPolicy implements DuplicateActionPolicy {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String RUNNING = "RUNNING";
    private static final String COMPLETED = "COMPLETED";
    private static final String INSERT_SQL = """
            INSERT INTO action_duplicate (
                scope_hash,
                tenant_id,
                action_id,
                idempotency_key,
                visibility_scope_hash,
                owner_run_id,
                state,
                version,
                result_status,
                result_code,
                result_message,
                result_output_json,
                result_retry_disposition,
                created_at,
                updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', 0, NULL, '', '', '{}', NULL, ?, ?)
            """;
    private static final String FIND_SQL = """
            SELECT scope_hash,
                   tenant_id,
                   action_id,
                   idempotency_key,
                   visibility_scope_hash,
                   owner_run_id,
                   state,
                   version,
                   result_status,
                   result_code,
                   result_message,
                   result_output_json,
                   result_retry_disposition,
                   created_at,
                   updated_at
            FROM action_duplicate
            WHERE scope_hash = ?
            """;
    private static final String COMPLETE_SQL = """
            UPDATE action_duplicate
            SET state = 'COMPLETED',
                version = version + 1,
                result_status = ?,
                result_code = ?,
                result_message = ?,
                result_output_json = ?,
                result_retry_disposition = ?,
                updated_at = ?
            WHERE scope_hash = ?
              AND tenant_id = ?
              AND action_id = ?
              AND idempotency_key = ?
              AND visibility_scope_hash = ?
              AND owner_run_id = ?
              AND state = 'RUNNING'
            """;
    private static final String RELEASE_SQL = """
            DELETE FROM action_duplicate
            WHERE scope_hash = ?
              AND tenant_id = ?
              AND action_id = ?
              AND idempotency_key = ?
              AND visibility_scope_hash = ?
              AND owner_run_id = ?
              AND state = 'RUNNING'
            """;

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final DuplicateVisibilityScopeResolver visibilityScopeResolver;

    public JdbcDuplicateActionPolicy(
            DataSource dataSource,
            ObjectMapper objectMapper,
            DuplicateVisibilityScopeResolver visibilityScopeResolver) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.visibilityScopeResolver = Objects.requireNonNull(
                visibilityScopeResolver,
                "visibilityScopeResolver must not be null");
    }

    public static JdbcDuplicateActionPolicy create(DataSource dataSource) {
        return create(dataSource, DuplicateVisibilityScopeResolver.tenantWide());
    }

    public static JdbcDuplicateActionPolicy create(
            DataSource dataSource,
            DuplicateVisibilityScopeResolver visibilityScopeResolver) {
        return new JdbcDuplicateActionPolicy(dataSource, new ObjectMapper(), visibilityScopeResolver);
    }

    @Override
    public DuplicateActionDecision reserve(ActionProposal proposal, ExecutionContext context) {
        Scope scope = scope(proposal, context);
        try {
            insertRunning(scope);
            return DuplicateActionDecision.accept();
        } catch (SQLException insertFailure) {
            Optional<StoredReservation> existing;
            try {
                existing = find(scope);
            } catch (RuntimeException readFailure) {
                insertFailure.addSuppressed(readFailure);
                throw new DuplicateActionStoreException(
                        "Failed to reserve or inspect durable duplicate scope",
                        insertFailure);
            }
            if (existing.isEmpty()) {
                throw new DuplicateActionStoreException(
                        "Failed to reserve durable duplicate scope",
                        insertFailure);
            }
            return decision(existing.orElseThrow());
        }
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
        Scope scope = scope(proposal, context);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(COMPLETE_SQL)) {
            int index = 1;
            statement.setString(index++, result.status().name());
            statement.setString(index++, result.code());
            statement.setString(index++, result.message());
            statement.setString(index++, writeJson(result.output()));
            statement.setString(index++, result.retryDisposition().name());
            statement.setLong(index++, Instant.now().toEpochMilli());
            index = bindScopeAndOwner(statement, index, scope);
            if (index != 13) {
                throw new IllegalStateException("Unexpected duplicate completion bind count: " + index);
            }
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new DuplicateActionStoreException(
                    "Failed to complete durable duplicate reservation",
                    exception);
        }
    }

    @Override
    public void release(ActionProposal proposal, ExecutionContext context, Throwable cause) {
        Scope scope = scope(proposal, context);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(RELEASE_SQL)) {
            int index = bindScopeAndOwner(statement, 1, scope);
            if (index != 7) {
                throw new IllegalStateException("Unexpected duplicate release bind count: " + index);
            }
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new DuplicateActionStoreException(
                    "Failed to release durable duplicate reservation",
                    exception);
        }
    }

    private void insertRunning(Scope scope) throws SQLException {
        long now = Instant.now().toEpochMilli();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            statement.setString(1, scope.scopeHash());
            statement.setString(2, scope.tenantId());
            statement.setString(3, scope.actionId());
            statement.setString(4, scope.idempotencyKey());
            statement.setString(5, scope.visibilityScopeHash());
            statement.setString(6, scope.ownerRunId());
            statement.setLong(7, now);
            statement.setLong(8, now);
            statement.executeUpdate();
        }
    }

    private Optional<StoredReservation> find(Scope expectedScope) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(FIND_SQL)) {
            statement.setString(1, expectedScope.scopeHash());
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                verifyScope(resultSet, expectedScope);
                return Optional.of(new StoredReservation(
                        resultSet.getString("owner_run_id"),
                        resultSet.getString("state"),
                        readResult(resultSet)));
            }
        } catch (SQLException exception) {
            throw new DuplicateActionStoreException(
                    "Failed to find durable duplicate reservation",
                    exception);
        }
    }

    private DuplicateActionDecision decision(StoredReservation reservation) {
        return switch (reservation.state()) {
            case RUNNING -> {
                if (reservation.ownerRunId() == null || reservation.ownerRunId().isBlank()) {
                    throw new DuplicateActionStoreException("Running duplicate owner is missing");
                }
                if (reservation.result() != null) {
                    throw new DuplicateActionStoreException("Running duplicate unexpectedly has a terminal result");
                }
                yield DuplicateActionDecision.reject("Duplicate action is already running.");
            }
            case COMPLETED -> {
                if (reservation.result() == null) {
                    throw new DuplicateActionStoreException("Completed duplicate result is missing");
                }
                yield DuplicateActionDecision.returnExisting(reservation.result());
            }
            default -> throw new DuplicateActionStoreException(
                    "Unknown durable duplicate state: " + reservation.state());
        };
    }

    private int bindScopeAndOwner(PreparedStatement statement, int index, Scope scope) throws SQLException {
        statement.setString(index++, scope.scopeHash());
        statement.setString(index++, scope.tenantId());
        statement.setString(index++, scope.actionId());
        statement.setString(index++, scope.idempotencyKey());
        statement.setString(index++, scope.visibilityScopeHash());
        statement.setString(index++, scope.ownerRunId());
        return index;
    }

    private void verifyScope(ResultSet resultSet, Scope expected) throws SQLException {
        if (!expected.tenantId().equals(resultSet.getString("tenant_id"))
                || !expected.actionId().equals(resultSet.getString("action_id"))
                || !expected.idempotencyKey().equals(resultSet.getString("idempotency_key"))
                || !expected.visibilityScopeHash().equals(resultSet.getString("visibility_scope_hash"))) {
            throw new DuplicateActionStoreException("Duplicate scope digest collision detected");
        }
    }

    private ActionExecutionResult readResult(ResultSet resultSet) throws SQLException {
        String status = resultSet.getString("result_status");
        if (status == null || status.isBlank()) {
            return null;
        }
        try {
            String retryDisposition = resultSet.getString("result_retry_disposition");
            if (retryDisposition == null || retryDisposition.isBlank()) {
                throw new DuplicateActionStoreException("Stored duplicate retry disposition is missing");
            }
            ActionExecutionResult result = new ActionExecutionResult(
                    ActionExecutionStatus.valueOf(status),
                    resultSet.getString("result_code"),
                    resultSet.getString("result_message"),
                    readMap(resultSet.getString("result_output_json")),
                    RetryDisposition.valueOf(retryDisposition));
            if (!result.terminal()) {
                throw new DuplicateActionStoreException("Stored duplicate result is not terminal");
            }
            return result;
        } catch (IllegalArgumentException exception) {
            throw new DuplicateActionStoreException("Stored duplicate result is invalid", exception);
        }
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (JsonProcessingException exception) {
            throw new DuplicateActionStoreException("Failed to serialize duplicate result", exception);
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException exception) {
            throw new DuplicateActionStoreException("Failed to deserialize duplicate result", exception);
        }
    }

    private Scope scope(ActionProposal proposal, ExecutionContext context) {
        Objects.requireNonNull(proposal, "proposal must not be null");
        Objects.requireNonNull(context, "context must not be null");
        String tenantId = requiredBounded(context.tenantId(), 128, "tenantId");
        String actionId = requiredBounded(proposal.actionId(), 255, "actionId");
        String idempotencyKey = requiredBounded(proposal.idempotencyKey(), 255, "idempotencyKey");
        String ownerRunId = requiredBounded(context.runId(), 64, "runId");
        String visibilityScope = Objects.requireNonNull(
                visibilityScopeResolver.resolve(proposal, context),
                "visibilityScopeResolver result must not be null").trim();
        String visibilityScopeHash = digest(visibilityScope);
        return new Scope(
                digest(tenantId, actionId, idempotencyKey, visibilityScope),
                tenantId,
                actionId,
                idempotencyKey,
                visibilityScopeHash,
                ownerRunId);
    }

    private static String requiredBounded(String value, int maximumLength, String fieldName) {
        String normalized = Objects.requireNonNull(value, fieldName + " must not be null").trim();
        if (normalized.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        if (normalized.length() > maximumLength) {
            throw new IllegalArgumentException(fieldName + " must be at most " + maximumLength + " characters");
        }
        return normalized;
    }

    private static String digest(String... components) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 must be available", exception);
        }
        for (String component : components) {
            byte[] bytes = component.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private record Scope(
            String scopeHash,
            String tenantId,
            String actionId,
            String idempotencyKey,
            String visibilityScopeHash,
            String ownerRunId) {
    }

    private record StoredReservation(
            String ownerRunId,
            String state,
            ActionExecutionResult result) {
    }
}
