-- =============================================================================
-- V10：长期记忆合规删除（用户数据主权，2026-12-12）
--
-- 背景：M2/M3 只提供长期记忆的写入与召回，缺完整删除权。 EsLtmStore.delete() 早已
-- 实现但全仓无调用点；状态模型只有 ACTIVE/INACTIVE，没有可审计的删除终态。本迁移
-- 补三件事：
--   1) long_term_memory 加 deleted_at —— 配合 status='DELETED' 做软删（物理行保留供审计）
--   2) memory_delete_tombstone —— 内容哈希墓碑，防蒸馏/工具把已删内容原样写回
--   3) memory_delete_audit —— append-only 删除审计（谁/何时/范围/条数，不存记忆正文）
--
-- 全清范围按用户拍板只清「长期记忆条目」，不动 session_summary（那是会话存档）。
-- tombstone 粒度按用户拍板用「内容哈希」：sha256(tenant_id:user_id:content)，能挡
-- 原样复活，又不像「整用户清空标记」那样误伤清空后新建的记忆。
--
-- 事实源仍是 MySQL；tombstone/审计均为共享存储，多 Pod 一致（CONSTITUTION §5）。
-- =============================================================================

-- 1. 软删时间戳：status='DELETED' 时写入，供审计与观测；NULL 表示未删除
ALTER TABLE long_term_memory
    ADD COLUMN deleted_at DATETIME NULL COMMENT '软删时间（status=DELETED 时写入，NULL 表示未删除）';

-- 2. 内容哈希墓碑：命中即拒写，防 M2 工具 / M3 蒸馏把删过的内容复活
--    唯一键天然幂等：并发删除同一内容不产生重复墓碑。
CREATE TABLE memory_delete_tombstone (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '墓碑 ID',
    tenant_id    BIGINT       NOT NULL                COMMENT '租户 ID',
    user_id      VARCHAR(128) NOT NULL                COMMENT '用户 ID',
    content_hash VARCHAR(64)  NOT NULL                COMMENT '内容哈希 sha256(tenant:user:content.trim())，十六进制',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '删除时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_tombstone (tenant_id, user_id, content_hash)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '长期记忆删除墓碑（防复活）';

-- 3. 删除审计：append-only，绝不存记忆正文（只存范围与条数）
CREATE TABLE memory_delete_audit (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '审计 ID',
    tenant_id     BIGINT       NOT NULL                COMMENT '租户 ID',
    user_id       VARCHAR(128) NOT NULL                COMMENT '被删记忆所属用户',
    operator_id   VARCHAR(128) NOT NULL                COMMENT '操作人 ID（当前登录用户，与 user_id 一致）',
    scope         VARCHAR(16)  NOT NULL                COMMENT '删除范围：SINGLE 单条 / ALL 全清',
    memory_id     BIGINT       NULL                     COMMENT '单条删除的目标 id；全清为 NULL',
    deleted_count INT          NOT NULL DEFAULT 0      COMMENT '本次实际置 DELETED 的条数',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '删除时间',
    PRIMARY KEY (id),
    KEY idx_delete_audit_user (tenant_id, user_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '长期记忆删除审计（append-only）';
