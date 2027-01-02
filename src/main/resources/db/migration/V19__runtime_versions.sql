-- 版本登记独立于诊断明细。所有历史行按租户隔离，不建立指向临时诊断的级联外键。
CREATE TABLE agent_component_version (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    component_key VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_kind VARCHAR(32) NOT NULL,
    source_revision VARCHAR(128) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_component (tenant_id, component_key, digest)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE agent_version_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    manifest_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    channel VARCHAR(16) NOT NULL,
    format_version VARCHAR(24) NOT NULL,
    components JSON NOT NULL COMMENT '按组件键和摘要引用本租户不可变组件',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_manifest (tenant_id, manifest_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE turn_version_binding (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    turn_id BIGINT NOT NULL,
    execution_id CHAR(36) NOT NULL,
    snapshot_id BIGINT NOT NULL,
    coverage VARCHAR(16) NOT NULL,
    usage_json JSON NULL COMMENT '由实际尝试生成的组件使用汇总，供版本比较',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_version_turn (tenant_id, turn_id),
    KEY idx_version_snapshot (tenant_id, snapshot_id, turn_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE turn_version_observation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    binding_id BIGINT NOT NULL,
    call_seq INT NOT NULL,
    attempt INT NOT NULL,
    stage VARCHAR(32) NOT NULL,
    branch_id VARCHAR(96) NOT NULL,
    trace_seq INT NULL,
    outcome VARCHAR(24) NOT NULL,
    evidence JSON NOT NULL COMMENT '实际组件引用和外部版本证据，禁止写入业务报文',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_version_attempt (tenant_id, binding_id, call_seq, attempt)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
