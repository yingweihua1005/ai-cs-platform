-- =============================================================================
-- V8: token 计量与用户日限额（tasks 3.4）
--
-- 背景：平台需要两块能力——① 每轮 token 用量可查（前端展示 + 平台对账）；
-- ② 用户日额度防滥用（准入层整轮拒绝）。本迁移只加列，不改既有语义。
--
-- 设计口径（用户 2026-12-09 拍板的 6 项决策）：
--   1) 平台级不拦截：本表四列是对账事实源，只汇总不设阈值闸门。
--   2) 阈值存哪：配置默认值 + tenant.daily_token_quota 按租户覆盖（NULL 用默认）。
--   3) 默认 100 万 token/用户/天（写在 application.yml，运营可改无需发版）。
--   4) 不做预扣：在途轮次允许略微超额但必须答完，超额只影响下一轮准入。
--   5) 金额这阶段不显示：cost_micro_cny 预留留空（定价/换算留 R6）。
--   6) 拒绝话术明确告知「你今日的 token 额度已经用完」。
--
-- 多实例：四列由各 Pod 在轮次收口时 UPDATE，值来自 Redis 轮级账本（按 turnId
-- 原子累加），不依赖进程内计数；平台对账走 SQL SUM，无热点写、无 TTL 问题。
-- =============================================================================

-- 1. turn 加轮级 token 汇总列：前端展示 + 平台 SQL 对账的唯一事实源。
--    INT NOT NULL DEFAULT 0：历史轮次与不涉及模型调用的路径（守卫拦截/失败）天然为 0，
--    不污染对账。无索引——对账是低频运营查询，加索引得不偿失。
ALTER TABLE turn
    ADD COLUMN input_tokens  INT NOT NULL DEFAULT 0 COMMENT '本轮输入 token 合计（各次模型调用累加）',
    ADD COLUMN output_tokens INT NOT NULL DEFAULT 0 COMMENT '本轮输出 token 合计（各次模型调用累加）',
    ADD COLUMN total_tokens  INT NOT NULL DEFAULT 0 COMMENT '本轮 token 合计（供应商 usage 口径）',
    ADD COLUMN model_calls   INT NOT NULL DEFAULT 0 COMMENT '本轮模型调用次数（含主链路；旁路小模型按实现口径）',
    ADD COLUMN cost_micro_cny BIGINT NULL COMMENT '预留：本轮费用（万分之一元，整数避免浮点误差）；本阶段不写入，R6 计费启用';

-- 2. tenant 加日额度覆盖列：NULL 表示用 application.yml 全局默认值。
--    按租户覆盖让运营能对不同合同客户设不同额度，改列即时生效（准入层每次读），无需重启。
ALTER TABLE tenant
    ADD COLUMN daily_token_quota INT NULL COMMENT '单用户每日 token 额度；NULL=用 ai.cs.model.token.daily-user-quota 全局默认';
