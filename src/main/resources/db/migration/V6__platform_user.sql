-- =============================================================================
-- V6：平台用户主账号表（统一身份体系，凭证与主账号分离）
--
-- 背景：此前渠道身份服务把「渠道凭证」直接当「平台账号」用（user_id=wecom:{external_user}
-- 字符串），导致：① 订单表 customer_user_id 是数字，字符串永远匹配不上；② MCP 工具
-- 要求纯数字 userId 做 HMAC 验签，字符串签名后验签失败；③ 换端的同一人变成多个账号。
--
-- 按「用户与凭证分离」模型（京东 unionId / 微信 openid↔unionid 同构）：
--   platform_user  = 用户主表，id 是平台唯一主账号（终身不变、跨端统一）
--   channel_identity / account = 身份绑定表，把各端凭证映射到主账号
--   turn / session / long_term_memory / 订单 / 物流 = 全部挂主账号 id
--
-- 主账号 id 与订单库 order-service.order.customer_user_id 共用同一数字空间：
-- 种子行对齐订单库已有账号（1/2/6/7），AUTO_INCREMENT 从 8 起，新分配不与存量撞号。
-- 跨库不建外键（订单服务是独立库），靠「同一数字空间」约定 + 本表作为号源保证一致。
--
-- 多实例：id 由 MySQL AUTO_INCREMENT 分配（全局唯一，不依赖进程内计数器）；
-- 首次接入的并发建号由 channel_identity 唯一键 uk_channel_identity 兜底回查。
-- =============================================================================

CREATE TABLE platform_user (
    id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '平台唯一主账号 ID（与订单 customer_user_id 同一数字空间）',
    tenant_id   BIGINT      NOT NULL COMMENT '租户 ID：主账号在租户内归属',
    status      VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE / DISABLED',
    created_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_tenant_status (tenant_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '平台用户主账号（所有业务表 user_id 的唯一号源）';

-- 种子：对齐订单库已有主账号（1/2/6/7），保证存量订单归属的主账号在本表有对应实体。
-- 显式指定 id 而非自增插入，确保号段与订单库严格一致。
INSERT INTO platform_user (id, tenant_id, status) VALUES
    (1, 1, 'ACTIVE'),
    (2, 1, 'ACTIVE'),
    (6, 1, 'ACTIVE'),
    (7, 1, 'ACTIVE');

-- 自增起点越过存量最大号（7），新企微用户从 8 起分配，不撞已有订单归属。
ALTER TABLE platform_user AUTO_INCREMENT = 8;
