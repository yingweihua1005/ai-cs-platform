-- =============================================================================
-- R1 初始表结构：11 张业务表（对应 design.md §4.1 / tasks 1.1~1.3）
--
-- 设计约定：
--   1. 除 tenant 主数据表外，所有业务表都带 tenant_id，由 MyBatis-Plus 租户拦截器
--      在 SQL 层自动注入条件（tasks 1.6）；tenant 表是白名单，不加租户条件。
--   2. 主键统一 BIGINT AUTO_INCREMENT（全局唯一，不依赖进程内计数器）。
--   3. 每张表都有 id / created_at / updated_at，便于审计与增量同步。
--   4. varchar 一律显式指定长度；长文本（消息正文、诊断 JSON、摘要）用 TEXT。
--   5. 唯一键与索引命名遵循 uk_ / idx_ 前缀，唯一键兼做幂等与去重的硬约束。
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. tenant：租户主数据（白名单表，自身没有 tenant_id 列）
-- -----------------------------------------------------------------------------
CREATE TABLE tenant (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '租户 ID',
    name        VARCHAR(128) NOT NULL                COMMENT '租户名称',
    status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE / DISABLED',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_tenant_name (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '租户主数据';

-- -----------------------------------------------------------------------------
-- 2. account：内部账号（Web 控制台登录用，BCrypt 口令哈希，不存明文）
-- -----------------------------------------------------------------------------
CREATE TABLE account (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '账号 ID',
    tenant_id     BIGINT       NOT NULL                COMMENT '所属租户 ID',
    username      VARCHAR(64)  NOT NULL                COMMENT '登录账号',
    password_hash VARCHAR(128) NOT NULL                COMMENT 'BCrypt 口令哈希，禁止明文或可逆加密',
    status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE / DISABLED',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_tenant_username (tenant_id, username),
    KEY idx_account_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '内部账号';

-- -----------------------------------------------------------------------------
-- 3. channel_identity：外部渠道身份 -> 内部 user_id / session_id 映射
--    群聊与单聊视为独立会话，靠 external_chat_id + chat_type 区分。
-- -----------------------------------------------------------------------------
CREATE TABLE channel_identity (
    id                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '映射 ID',
    tenant_id         BIGINT       NOT NULL                COMMENT '租户 ID',
    channel           VARCHAR(32)  NOT NULL                COMMENT '渠道：wecom / app / web',
    external_user_id  VARCHAR(128) NOT NULL                COMMENT '渠道侧用户标识（企微 userid）',
    external_chat_id  VARCHAR(128) NOT NULL DEFAULT ''      COMMENT '渠道侧会话标识（群 chatid；单聊为空串）',
    chat_type         VARCHAR(16)  NOT NULL DEFAULT 'single' COMMENT '会话类型：group / single',
    user_id           VARCHAR(128) NOT NULL                COMMENT '映射到的内部用户 ID',
    session_id        BIGINT       NULL                     COMMENT '当前绑定的内部会话 ID',
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_channel_identity (tenant_id, channel, external_user_id, external_chat_id),
    KEY idx_channel_identity_user (tenant_id, user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '渠道身份映射';

-- -----------------------------------------------------------------------------
-- 4. session：会话生命周期
-- -----------------------------------------------------------------------------
CREATE TABLE session (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '会话 ID',
    tenant_id  BIGINT       NOT NULL                COMMENT '租户 ID',
    user_id    VARCHAR(128) NOT NULL                COMMENT '所属用户 ID',
    title      VARCHAR(256) NOT NULL DEFAULT ''      COMMENT '会话标题（可由首轮问题生成）',
    status     VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE / CLOSED',
    closed_at  DATETIME     NULL                     COMMENT '关闭时间',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_session_tenant_user (tenant_id, user_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会话';

-- -----------------------------------------------------------------------------
-- 5. turn：对话轮次（幂等硬约束在 uk(tenant_id, user_id, idempotency_key)）
-- -----------------------------------------------------------------------------
CREATE TABLE turn (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '轮次 ID',
    tenant_id       BIGINT       NOT NULL                COMMENT '租户 ID',
    session_id      BIGINT       NOT NULL                COMMENT '所属会话 ID',
    user_id         VARCHAR(128) NOT NULL                COMMENT '提问用户 ID',
    idempotency_key VARCHAR(128) NOT NULL                COMMENT '幂等键（客户端生成，防网络重试重复执行）',
    user_message    TEXT         NOT NULL                COMMENT '用户原始提问',
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING/RUNNING/SUCCEEDED/FAILED/INTERRUPTED',
    answer          TEXT         NULL                     COMMENT '最终答复（流式结束后落库）',
    error_reason    VARCHAR(512) NOT NULL DEFAULT ''      COMMENT '失败原因（对用户可理解的脱敏描述）',
    trace_id        VARCHAR(64)  NOT NULL DEFAULT ''      COMMENT '链路追踪号，串起日志与诊断',
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    finished_at     DATETIME     NULL                     COMMENT '终态时间',
    updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_turn_idempotency (tenant_id, user_id, idempotency_key),
    KEY idx_turn_session (tenant_id, session_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '对话轮次';

-- -----------------------------------------------------------------------------
-- 6. turn_event：轮次事件（seq 全局唯一，SSE 续读与渠道补偿的同一事实源）
-- -----------------------------------------------------------------------------
CREATE TABLE turn_event (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '事件 ID',
    tenant_id  BIGINT       NOT NULL                COMMENT '租户 ID',
    turn_id    BIGINT       NOT NULL                COMMENT '所属轮次 ID',
    seq        BIGINT       NOT NULL                COMMENT '轮内单调事件序号（Redis INCR 生成）',
    type       VARCHAR(32)  NOT NULL                COMMENT '事件类型：turn_started/text_delta/turn_finished 等',
    payload    TEXT         NULL                     COMMENT '事件载荷 JSON',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_turn_event_seq (turn_id, seq),
    KEY idx_turn_event_turn (turn_id, seq)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '轮次事件';

-- -----------------------------------------------------------------------------
-- 7. turn_diagnostic：轮次诊断（turn_id 唯一，详情 JSON 树打码后落库）
-- -----------------------------------------------------------------------------
CREATE TABLE turn_diagnostic (
    id                 BIGINT       NOT NULL AUTO_INCREMENT COMMENT '诊断 ID',
    turn_id            BIGINT       NOT NULL                COMMENT '所属轮次 ID（唯一）',
    tenant_id          BIGINT       NOT NULL                COMMENT '租户 ID',
    session_id         BIGINT       NOT NULL                COMMENT '会话 ID',
    user_id            VARCHAR(128) NOT NULL                COMMENT '用户 ID',
    user_message_masked VARCHAR(512) NOT NULL DEFAULT ''     COMMENT '用户提问摘要（PII 打码 + 截断）',
    status             VARCHAR(16)  NOT NULL                COMMENT '轮次终态',
    total_ms           BIGINT       NOT NULL DEFAULT 0      COMMENT '墙钟总耗时（毫秒，并行节点按并集口径）',
    detail_json        TEXT         NULL                     COMMENT '诊断详情 JSON（已脱敏）',
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_turn_diagnostic_turn (turn_id),
    KEY idx_turn_diagnostic_tenant (tenant_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '轮次诊断';

-- -----------------------------------------------------------------------------
-- 8. long_term_memory：长期记忆（稳定偏好，排除订单号/单笔金额/PII）
-- -----------------------------------------------------------------------------
CREATE TABLE long_term_memory (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '记忆 ID',
    tenant_id   BIGINT       NOT NULL                COMMENT '租户 ID',
    user_id     VARCHAR(128) NOT NULL                COMMENT '所属用户 ID',
    content     VARCHAR(1024) NOT NULL               COMMENT '稳定偏好内容（蒸馏产出，不含 PII）',
    source      VARCHAR(32)  NOT NULL DEFAULT 'DISTILL' COMMENT '来源：DISTILL / MANUAL',
    status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE / INACTIVE',
    expires_at  DATETIME     NULL                     COMMENT '过期时间，NULL 表示永不过期',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_memory_user (tenant_id, user_id, status, expires_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '长期记忆';

-- -----------------------------------------------------------------------------
-- 9. session_summary：会话摘要（uk(session_id) 保证重复关闭幂等）
-- -----------------------------------------------------------------------------
CREATE TABLE session_summary (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '摘要 ID',
    session_id   BIGINT       NOT NULL                COMMENT '所属会话 ID（唯一）',
    tenant_id    BIGINT       NOT NULL                COMMENT '租户 ID',
    summary_json TEXT         NULL                     COMMENT '摘要 JSON（结构化要点）',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_session_summary_session (session_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会话摘要';

-- -----------------------------------------------------------------------------
-- 10. channel_msg_dedup：渠道消息去重（按 msg_id 防重复投递产生第二轮）
-- -----------------------------------------------------------------------------
CREATE TABLE channel_msg_dedup (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '去重记录 ID',
    tenant_id  BIGINT       NOT NULL                COMMENT '租户 ID',
    channel    VARCHAR(32)  NOT NULL                COMMENT '渠道：wecom',
    msg_id     VARCHAR(128) NOT NULL                COMMENT '渠道消息 ID（msgid）',
    turn_id    BIGINT       NOT NULL                COMMENT '去重命中的轮次 ID',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（按此字段做 TTL 清理）',
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_channel_msg_dedup (tenant_id, channel, msg_id),
    KEY idx_channel_msg_dedup_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '渠道消息去重';

-- -----------------------------------------------------------------------------
-- 11. channel_feedback：企微用户反馈（R5 评测的真实数据入口）
-- -----------------------------------------------------------------------------
CREATE TABLE channel_feedback (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '反馈 ID',
    tenant_id   BIGINT       NOT NULL                COMMENT '租户 ID',
    turn_id     BIGINT       NOT NULL                COMMENT '关联轮次 ID（由反馈 id 反查）',
    feedback_id VARCHAR(128) NOT NULL                COMMENT '渠道反馈事件 ID（stream.feedback.id）',
    rating      VARCHAR(16)  NOT NULL DEFAULT ''      COMMENT '评分：like / dislike 等',
    comment     VARCHAR(1024) NOT NULL DEFAULT ''     COMMENT '用户附带的文字反馈',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_channel_feedback_id (feedback_id),
    KEY idx_channel_feedback_turn (tenant_id, turn_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '渠道反馈';
