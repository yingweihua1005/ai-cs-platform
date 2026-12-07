-- =============================================================================
-- V3：会话蒸馏状态字段（M3）
--
-- 背景：V1 建的 session_summary 只有 id/session_id(uk)/tenant_id/summary_json/时间，
-- 缺蒸馏状态、重试计数、错误原因，无法落"失败告警 + 重试语义"（tasks 4.4）。
-- user_id 补齐归属，便于按租户+用户隔离查询（与 session 一致）。
--
-- 幂等基石 uk(session_id) 保留不动：重复关闭同一会话不产生第二条摘要（tasks 4.5）。
-- 事实源仍是 MySQL；ES/embedding 沿用 M2，不新增存储基建。
-- =============================================================================

ALTER TABLE session_summary
    ADD COLUMN user_id VARCHAR(128) NULL COMMENT '摘要归属用户（与 session 一致）',
    ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'DISTILL_PENDING'
        COMMENT '蒸馏状态：DISTILL_PENDING / DISTILL_DONE / DISTILL_FAILED',
    ADD COLUMN retry_count INT NOT NULL DEFAULT 0 COMMENT '蒸馏重试次数',
    ADD COLUMN last_error VARCHAR(512) NULL COMMENT '最近一次失败原因（脱敏，不存原始 PII）';

-- 失败重试扫描走索引，避免多实例高频扫描全表
ALTER TABLE session_summary
    ADD INDEX idx_ss_status (status, id);
