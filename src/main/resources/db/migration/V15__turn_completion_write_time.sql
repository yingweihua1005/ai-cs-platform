-- 业务提交后的发送时钟独立记录，重放不能重置首段时间。
ALTER TABLE turn_completion ADD COLUMN first_write_ms BIGINT NULL;
