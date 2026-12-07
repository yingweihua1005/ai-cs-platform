-- -----------------------------------------------------------------------------
-- R3 意图路由与多智能体编排（tasks 1.2，design.md §7）
-- turn 表扩三列：意图标签 / 路由目标 / 订单号槽位。
-- 既存行不回填（历史轮次发生在多智能体层之前，回填即伪造数据）。
-- -----------------------------------------------------------------------------

ALTER TABLE turn
    ADD COLUMN intent        VARCHAR(128) NULL DEFAULT NULL
        COMMENT '意图标签（多标签逗号分隔，R3 路由层写入；NULL=多智能体层未启用）'
        AFTER user_message,
    ADD COLUMN routed_agent  VARCHAR(32)  NULL DEFAULT NULL
        COMMENT '路由目标：domain id / main / mixed（R3 路由层写入）'
        AFTER intent,
    ADD COLUMN slot_order_no VARCHAR(64)  NULL DEFAULT NULL
        COMMENT '订单号槽位（当前句或会话上文解析，回写进轮次供排障与审计）'
        AFTER routed_agent;

-- 按标签检索（运营查「订单类问题今天多少轮」这类统计）
ALTER TABLE turn
    ADD KEY idx_turn_intent (tenant_id, intent(64));
