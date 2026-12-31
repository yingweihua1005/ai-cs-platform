-- 同一应用内的执行栅栏、终态交付进度和按账号授权。老轮次允许没有执行代次。
ALTER TABLE turn ADD COLUMN execution_id CHAR(36) NULL,
    ADD COLUMN delivery_mode VARCHAR(12) NULL,
    ADD INDEX idx_turn_owner_recent (tenant_id,user_id,created_at,id),
    ADD INDEX idx_turn_owner_session (tenant_id,user_id,session_id,created_at,id),
    ADD INDEX idx_turn_reap (status,updated_at,id);
ALTER TABLE turn_diagnostic ADD COLUMN schema_version SMALLINT NOT NULL DEFAULT 1,
    ADD COLUMN answer_masked VARCHAR(512) NULL,
    ADD COLUMN expires_at DATETIME NULL,
    ADD COLUMN timing_valid TINYINT NULL,
    ADD INDEX idx_diagnostic_expiry (expires_at,turn_id);
CREATE TABLE diagnostic_grant (
    tenant_id BIGINT NOT NULL, account_id BIGINT NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 0, expires_at DATETIME NOT NULL,
    PRIMARY KEY (tenant_id,account_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE turn_completion (
    turn_id BIGINT NOT NULL, tenant_id BIGINT NOT NULL, execution_id CHAR(36) NOT NULL,
    delivery_mode VARCHAR(12) NOT NULL, terminal_seq BIGINT NULL,
    snapshot_state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    delivery_state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    claim_version BIGINT NOT NULL DEFAULT 0, owner VARCHAR(64) NULL, lease_until DATETIME NULL,
    retry_at DATETIME NULL, attempts INT NOT NULL DEFAULT 0, reason_code VARCHAR(48) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (turn_id), KEY idx_completion_retry(retry_at,turn_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
