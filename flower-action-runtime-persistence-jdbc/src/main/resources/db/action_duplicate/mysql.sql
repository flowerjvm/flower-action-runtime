CREATE TABLE action_duplicate (
    scope_hash CHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    action_id VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    visibility_scope_hash CHAR(64) NOT NULL,
    owner_run_id VARCHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    result_status VARCHAR(32) NULL,
    result_code VARCHAR(128) NOT NULL,
    result_message VARCHAR(2048) NOT NULL,
    result_output_json LONGTEXT NOT NULL,
    result_retry_disposition VARCHAR(32) NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);

CREATE INDEX idx_action_duplicate_owner
    ON action_duplicate (tenant_id, owner_run_id, state);
