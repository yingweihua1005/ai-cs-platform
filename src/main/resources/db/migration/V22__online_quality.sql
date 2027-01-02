ALTER TABLE turn
    ADD COLUMN quality_evidence MEDIUMTEXT NULL COMMENT '成功轮次中已核对模型输入的可作答知识正文，无确认时为空',
    ADD COLUMN feedback_rating TINYINT NULL COMMENT '用户最新满意度，1至5星，未反馈为空',
    ADD COLUMN feedback_resolved BOOLEAN NULL COMMENT '用户最新反馈是否解决，未反馈为空',
    ADD COLUMN feedback_version BIGINT NOT NULL DEFAULT 0 COMMENT '反馈修订序号，零表示尚无评价',
    ADD COLUMN feedback_first_ms BIGINT NULL COMMENT '首次反馈的 Unix 毫秒时间，未反馈为空',
    ADD COLUMN feedback_ms BIGINT NULL COMMENT '最近反馈的 Unix 毫秒时间，未反馈为空',
    ADD INDEX idx_turn_feedback (tenant_id,user_id,feedback_ms,id);
