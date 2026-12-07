-- =============================================================================
-- V2：长期记忆向量化 + 本轮召回命中落库（M2）
--
-- 背景：V1 建的 long_term_memory 只有结构化条目，缺向量化状态；ES 派生索引需要
-- 知道哪些行已 embed、用的哪个模型，换模型时按版本差全量重建。召回命中 id 落在
-- turn 上，供"记忆查看界面"标注本轮用了哪条（M2-f）。
--
-- 事实源仍是 MySQL，ES 索引由代码侧幂等 bootstrap，不进 Flyway。
-- =============================================================================

-- 1. long_term_memory 补向量化列
ALTER TABLE long_term_memory
    ADD COLUMN embedding_status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        COMMENT '向量化状态：PENDING / DONE / FAILED',
    ADD COLUMN embedding_model VARCHAR(64) NULL
        COMMENT '生成向量所用模型名（换模型按版本差重建索引）',
    ADD COLUMN source_turn_id BIGINT NULL
        COMMENT '产生该记忆的轮次 ID（审计溯源）';

-- 补偿任务扫描 PENDING/FAILED 行必须走索引，避免全表扫（多实例高频扫描）
ALTER TABLE long_term_memory
    ADD INDEX idx_embedding_status (embedding_status, id);

-- 2. turn 补本轮召回命中 id 列表（JSON 数组字符串，如 [1,5,9]）
ALTER TABLE turn
    ADD COLUMN recalled_memory_ids VARCHAR(512) NULL
        COMMENT '本轮注入的长期记忆 ID 列表（JSON 数组），供记忆查看界面标注命中';
