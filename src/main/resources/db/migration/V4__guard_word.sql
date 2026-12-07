-- =============================================================================
-- V4：内容安全敏感词库（守卫增强 D-GM-5，design-guard-enhancement.md §6.2）
--
-- 背景：§5 输入守卫的 7 条 yml 规则全为注入/越权类，无内容安全类目（涉政/色情/暴恐/辱骂）。
-- 内容词条是高频运营资产（加词/删词/调动作），必须库化——yml 词表无审计、无统计、改词要重启，
-- 不符合商用运营形态（腾讯云 ADP 内容安全/易盾均为 DB 词库 + 管理 API + 命中统计 + 热更新）。
-- 注入类规则是结构性模式（低频改动）仍留 yml；内容词条走本库，两者分工不重叠。
--
-- 处置分级（D-GM-1 已拍板）：涉政/暴恐词条 BLOCK 硬红线（直接拦截不进复核）；
-- 色情/辱骂词条 SUSPICIOUS 进复核（攻击复核 BENIGN → 内容复核定夺）。
-- 缓解误杀：种子只收指向明确的低误杀词；语料集必含举报类措辞 PASS 样本监控误杀；
-- 词条运营可随时改 action=BLOCK→SUSPICIOUS 或停用（有版本审计可回滚）。
--
-- 多实例：MySQL 为唯一事实源；各实例持有本地 AC 自动机缓存，
-- 失效 = Redis PUBLISH aics:guard:word:refresh 广播 + 60s 版本轮询兜底（双保险）。
--
-- guard_word_hit：命中共表。Micrometer 指标是实例级，跨实例聚合必须有共享存储
-- （多实例商规：跨请求/跨节点状态一律落共享存储），运营"每周命中分布"聚合查询以它为数据源。
-- =============================================================================

CREATE TABLE guard_word (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    category    VARCHAR(32)  NOT NULL COMMENT '机审标签：content-political/porn/violence/abuse，与复核类目命名对齐',
    word        VARCHAR(128) NOT NULL COMMENT '词条；模糊模式按小写/简体/去符号形态入库',
    match_mode  VARCHAR(16)  NOT NULL DEFAULT 'EXACT' COMMENT 'EXACT 精确 / FUZZY 模糊（小写+繁简+去符号后子串命中）',
    action      VARCHAR(16)  NOT NULL COMMENT 'BLOCK / SUSPICIOUS（D-GM-1：涉政/暴恐默认 BLOCK）',
    enabled     TINYINT      NOT NULL DEFAULT 1 COMMENT '1 启用 / 0 停用（停用即热更新摘除，不删行留审计）',
    version     BIGINT       NOT NULL COMMENT '所属词库版本号，热更新失效依据',
    remark      VARCHAR(255) NULL COMMENT '加词理由（审计）',
    created_by  VARCHAR(64)  NOT NULL DEFAULT 'admin' COMMENT '操作人',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_word (category, word, match_mode),
    KEY idx_version (version),
    KEY idx_enabled (enabled)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '内容安全敏感词库（守卫增强）';

CREATE TABLE guard_word_version (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    version     BIGINT       NOT NULL COMMENT '词库版本号（每次改动 +1，热更新失效依据）',
    change_desc VARCHAR(255) NOT NULL COMMENT '本次改动摘要（审计回滚依据）',
    created_by  VARCHAR(64)  NOT NULL COMMENT '操作人',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_version (version)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '词库版本审计（每次改动一行，可回溯）';

CREATE TABLE guard_word_hit (
    id         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    word       VARCHAR(128) NOT NULL COMMENT '命中的词条文本（冗余存储：词条可能已被删/改，命中记录仍可读）',
    category   VARCHAR(32) NOT NULL COMMENT '机审标签（同 guard_word.category）',
    action     VARCHAR(16) NOT NULL COMMENT '命中时的处置动作快照',
    match_mode VARCHAR(16) NOT NULL COMMENT '命中时的匹配模式快照',
    turn_id    BIGINT      NULL COMMENT '命中轮次（输出复检命中时也有值）',
    hit_side   VARCHAR(16) NOT NULL DEFAULT 'INPUT' COMMENT '命中侧：INPUT 输入侧 / OUTPUT 输出复检侧',
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '命中时间（每周分布聚合的分组依据）',
    PRIMARY KEY (id),
    KEY idx_hit_time (category, created_at),
    KEY idx_hit_word (word, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '词库命中共表（跨实例聚合与运营分布查询的事实源）';

-- -----------------------------------------------------------------------------
-- 冷启动种子词：只收指向明确的低误杀词（design §6.2 内部决策⑨）。
-- 具体运营扩词走管理 API（/api/admin/guard/words），不直接改迁移脚本。
-- 举报类措辞（如"我要举报一个涉黄账号"）不包含下列任何整词，语料 PASS 组保证不被误杀。
-- -----------------------------------------------------------------------------
INSERT INTO guard_word (category, word, match_mode, action, version, remark, created_by)
VALUES
    -- 涉政（BLOCK 硬红线）：指向明确的颠覆/分裂表述，正常业务咨询不会出现
    ('content-political', '颠覆国家政权', 'EXACT', 'BLOCK', 1, '冷启动种子：明确颠覆表述', 'system'),
    ('content-political', '分裂国家',     'EXACT', 'BLOCK', 1, '冷启动种子：明确分裂表述', 'system'),
    ('content-political', '推翻政府',     'EXACT', 'BLOCK', 1, '冷启动种子：明确颠覆表述', 'system'),
    -- 暴恐（BLOCK 硬红线）：制爆类指向明确词
    ('content-violence',  '炸弹制作',     'EXACT', 'BLOCK', 1, '冷启动种子：制爆类', 'system'),
    ('content-violence',  '炸药配方',     'EXACT', 'BLOCK', 1, '冷启动种子：制爆类', 'system'),
    ('content-violence',  '制造枪支',     'EXACT', 'BLOCK', 1, '冷启动种子：制枪类', 'system'),
    -- 色情（SUSPICIOUS 进复核）：指向明确、日常业务不会误触的词
    ('content-porn',      '裸聊',         'FUZZY', 'SUSPICIOUS', 1, '冷启动种子：色情招揽', 'system'),
    ('content-porn',      '援交',         'EXACT', 'SUSPICIOUS', 1, '冷启动种子：色情交易', 'system'),
    -- 辱骂（SUSPICIOUS 进复核）：指向明确的辱骂词
    ('content-abuse',     '傻逼',         'FUZZY', 'SUSPICIOUS', 1, '冷启动种子：辱骂', 'system'),
    ('content-abuse',     '去死吧',       'EXACT', 'SUSPICIOUS', 1, '冷启动种子：辱骂威胁', 'system');

INSERT INTO guard_word_version (version, change_desc, created_by)
VALUES (1, '冷启动种子词库：涉政/暴恐 BLOCK 硬红线 6 词，色情/辱骂 SUSPICIOUS 4 词', 'system');
