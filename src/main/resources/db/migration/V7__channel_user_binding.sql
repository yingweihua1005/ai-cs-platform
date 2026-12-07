-- =============================================================================
-- V7：渠道凭证 → 平台主账号绑定表（补齐 V6 身份模型的「凭证与主账号分离」）
--
-- V6 建了 platform_user 号源，但 channel_identity 的唯一键是
-- (tenant_id, channel, external_user_id, external_chat_id)：同一企微 userid 在
-- 单聊 / 群 A / 群 B 是三行。若每行各自 allocate() 一个主账号，就退化成
-- 「换一个聊天上下文就换一个账号」——订单查询、跨端记忆、配额全部按人分裂。
--
-- 正确模型（京东 unionId / 微信 openid↔unionid 同构）：
--   channel_user_binding：凭证 → 主账号，uk(tenant, channel, external_user_id)
--        保证同一渠道凭证在租户内永远指向同一个数字主账号；
--   channel_identity：    凭证 + 会话上下文 → session_id，uk 含 external_chat_id，
--        保证单聊 / 各群会话天然隔离。
--   platform_user：       主账号号源，只负责分配全局唯一 id。
--
-- 多实例：uk 兜底并发首次绑定，冲突方回查胜者行并回收刚分配的孤儿主账号；
-- 自增 id 由 MySQL AUTO_INCREMENT 分配（不用进程内计数器）。
-- =============================================================================

CREATE TABLE channel_user_binding (
    id               BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    tenant_id        BIGINT      NOT NULL COMMENT '租户 ID',
    channel          VARCHAR(32) NOT NULL COMMENT '渠道：wecom / app / web',
    external_user_id VARCHAR(128) NOT NULL COMMENT '渠道凭证：企微 userid / App unionid / Web 登录标识',
    user_id          BIGINT      NOT NULL COMMENT '平台主账号 ID（platform_user.id）',
    created_at       DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at       DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_channel_user_binding (tenant_id, channel, external_user_id),
    KEY idx_binding_user (tenant_id, user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '渠道凭证到平台主账号的绑定（一人一号，跨会话/跨端稳定）';

-- 存量回填：V6 之后已落库的渠道身份行（user_id 已是数字主账号）反向建立绑定。
-- 同一凭证若因 V6 的按行分配产生多个主账号，取最小号收敛为一个（其余号源废弃，
-- 不影响历史订单——订单归属的 6 号仍是最常见值）。非数字历史行不回填，留给下次
-- 首次接入走绑定表新建。
INSERT INTO channel_user_binding (tenant_id, channel, external_user_id, user_id)
SELECT tenant_id, channel, external_user_id, MIN(CAST(user_id AS UNSIGNED))
FROM channel_identity
WHERE user_id REGEXP '^[0-9]+$'
GROUP BY tenant_id, channel, external_user_id;
