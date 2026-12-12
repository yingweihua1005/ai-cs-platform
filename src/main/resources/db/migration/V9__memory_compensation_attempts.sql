-- =============================================================================
-- V9：长期记忆向量化补偿的连续失败计数（M2 缺陷修复）
--
-- 背景：补偿任务此前固定以 attempt=1 调用 compensate()，而置 FAILED 的条件是
-- attempt >= compensationMaxRetries（默认 3），导致 FAILED 状态与告警分支永不可达，
-- 表现为「无限重试且运维无感知」。本迁移补一列持久化连续失败次数，让状态机真正闭环。
--
-- 事实源仍是 MySQL；计数随条目落库，多实例共享，不依赖任何进程内状态。
-- =============================================================================

-- 连续失败次数：成功补偿清零，失败 +1；达 compensation-max-retries 置 FAILED 并告警一次
ALTER TABLE long_term_memory
    ADD COLUMN embedding_attempts INT NOT NULL DEFAULT 0
        COMMENT '向量化补偿连续失败次数（成功清零，达上限置 FAILED 并告警）';
