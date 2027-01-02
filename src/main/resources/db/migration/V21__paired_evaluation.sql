-- 只标识执行时同实例的普通装配，不改写签名原件或历史空关联。
ALTER TABLE turn_version_binding
    ADD COLUMN paired_manifest_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL
        COMMENT '评测执行当时同实例的普通装配摘要，普通或未采集为 NULL',
    ADD INDEX idx_paired_manifest (tenant_id, paired_manifest_id, turn_id);
ALTER TABLE eval_trial ADD INDEX idx_trial_run (tenant_id,run_id,id);
