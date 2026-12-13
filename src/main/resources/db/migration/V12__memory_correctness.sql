-- =============================================================================
-- V12：长期记忆正确性补全（codex 复核 P0/P1，2026-12-12）
--
-- 背景：V10 已补合规删除、V11 补 turn 输入审计。本迁移解决 codex 指出的四类真缺陷：
--   1) 删除竞态：写入/补偿用旧实体 updateById 覆盖 DELETED → 加 version 乐观锁 + 条件更新守卫；
--   2) 重复写入/更正语义：加内容哈希唯一键、来源会话、断言类型、作用域、替代关系；
--   3) 补偿积压：加 next_retry_at 退避 + 优先级排序；
--   4) ES 删除失败无重试队列 + 注入诊断不真实：加 outbox 与 trace 表。
--
-- 多实例前提：所有状态在 MySQL/Redis 共享存储，无 JVM 进程内状态。
-- =============================================================================

-- 1. 记忆事实源：并发守卫 + 来源语义 + 去重 + 补偿退避
ALTER TABLE long_term_memory
    ADD COLUMN version INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本：条件更新守卫，防旧的 DONE/PENDING 覆盖 DELETED',
    ADD COLUMN content_hash VARCHAR(64) NULL COMMENT '内容哈希 sha256(tenant:user:content.trim())，与墓碑同源，用于业务去重',
    ADD COLUMN source_session_id BIGINT NULL COMMENT '产生该记忆的会话 ID（MANUAL 路径写入；DISTILL 另有 source_turn_id）',
    ADD COLUMN assertion_type VARCHAR(32) NULL COMMENT '断言类型：USER_CONFIRMED / MODEL_INFERRED / SESSION_BOUND',
    ADD COLUMN scope VARCHAR(32) NULL COMMENT '作用范围：GLOBAL / SESSION',
    ADD COLUMN supersedes_id BIGINT NULL COMMENT '被本条更正/替代的旧记忆 ID（更正语义）',
    ADD COLUMN next_retry_at DATETIME NULL COMMENT '下次补偿时间（退避）；NULL=立即可补偿';

-- 回填历史行的 content_hash：每组「同 tenant+user+内容」只给最早一条回填，
-- 其余重复行留 NULL（唯一键允许多个 NULL）——存量重复数据不丢、不去重副作用，
-- 只是不再参与 V12 的内容去重唯一键。历史行仍可被召回（status 不变），新写入走唯一键防重。
UPDATE long_term_memory l
JOIN (
    SELECT id FROM (
        SELECT id, ROW_NUMBER() OVER (
            PARTITION BY tenant_id, user_id,
                         SHA2(CONCAT(tenant_id, ':', user_id, ':', TRIM(content)), 256)
            ORDER BY id ASC) rn
        FROM long_term_memory WHERE content IS NOT NULL
    ) ranked WHERE rn = 1
) keep ON keep.id = l.id
SET l.content_hash = SHA2(CONCAT(l.tenant_id, ':', l.user_id, ':', TRIM(l.content)), 256)
WHERE l.content IS NOT NULL AND l.content_hash IS NULL;

-- 去重完成后再建唯一键，避免存量重复行导致迁移失败
ALTER TABLE long_term_memory
    ADD UNIQUE KEY uk_ltm_content (tenant_id, user_id, content_hash);

-- 2. ES 删除 outbox：软删事务内落队列，独立 job 重试，失败退避
CREATE TABLE memory_es_delete_outbox (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '队列 ID',
    tenant_id     BIGINT       NOT NULL COMMENT '租户 ID',
    user_id       VARCHAR(128) NOT NULL COMMENT '用户 ID',
    memory_id     BIGINT       NOT NULL COMMENT '待删 ES 文档对应的记忆 ID',
    status        VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / DONE / FAILED',
    attempts      INT          NOT NULL DEFAULT 0 COMMENT '已尝试次数',
    next_retry_at DATETIME     NULL COMMENT '下次重试时间；NULL=立即可试',
    last_error    VARCHAR(512) NULL COMMENT '最近一次失败原因（脱敏截断）',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入队时间',
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_es_delete_memory (tenant_id, user_id, memory_id),
    KEY idx_es_delete_pending (status, next_retry_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '长期记忆 ES 删除重试队列';

-- 3. 注入诊断 trace：按轮记录候选/淘汰/实际注入/降级原因，供排障与评测闭环
CREATE TABLE memory_injection_trace (
    id             BIGINT       NOT NULL AUTO_INCREMENT COMMENT 'trace ID',
    tenant_id      BIGINT       NOT NULL COMMENT '租户 ID',
    user_id        VARCHAR(128) NOT NULL COMMENT '用户 ID',
    session_id     VARCHAR(128) NULL COMMENT '会话 ID（中间件 context 提供）',
    candidate_ids  TEXT         NULL COMMENT 'ES 原始候选 ID 编码（JSON 数组，保留排名）',
    rejected_json  TEXT         NULL COMMENT '淘汰明细（JSON 数组：id + reason）',
    injected_ids   TEXT         NULL COMMENT '真正拼进模型输入的记忆 ID 编码',
    summary_ids    TEXT         NULL COMMENT '摘要注入的 session_summary ID 编码',
    summary_count  INT          NOT NULL DEFAULT 0 COMMENT '注入的摘要份数',
    latency_ms     INT          NOT NULL DEFAULT 0 COMMENT '召回耗时毫秒',
    degrade_reason VARCHAR(128) NULL COMMENT '降级原因（ES/embed/Redis/DB 故障）',
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本轮时间',
    PRIMARY KEY (id),
    KEY idx_injection_trace_user (tenant_id, user_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '长期记忆注入诊断轨迹';
