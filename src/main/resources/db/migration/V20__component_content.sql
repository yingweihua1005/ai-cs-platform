-- V19 已有数据保持 NULL，绝不按当前配置追填。沿用 (tenant_id, component_key, digest) 唯一键。
ALTER TABLE agent_component_version
    ADD COLUMN component_type VARCHAR(32) NULL COMMENT '组件类型',
    ADD COLUMN content_format VARCHAR(12) NULL COMMENT 'TEXT 或 JSON',
    ADD COLUMN content LONGTEXT NULL COMMENT '脱敏后的静态内容或制品引用，无用户调用载荷';
