-- 停写并停止旧调度器后执行。保留已有快照与交付状态，不能因升级重置已耗尽的预算。
ALTER TABLE turn_completion
    ADD COLUMN delivery_retry_at DATETIME NULL,
    ADD COLUMN delivery_attempts INT NOT NULL DEFAULT 0,
    ADD INDEX idx_completion_delivery_retry(delivery_retry_at,turn_id);

UPDATE turn_completion
SET delivery_retry_at = COALESCE(retry_at, CURRENT_TIMESTAMP),
    delivery_attempts = attempts
WHERE delivery_state IN ('PENDING','RETRY');

UPDATE turn_completion SET retry_at = NULL
WHERE retry_at IS NOT NULL AND snapshot_state <> 'PENDING';
