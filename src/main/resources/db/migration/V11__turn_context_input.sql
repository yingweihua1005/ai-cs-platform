-- 短期上下文只接受有守卫放行证据的提问；审计原文继续保留在 user_message。
ALTER TABLE turn ADD COLUMN model_user_message TEXT NULL COMMENT '经输入守卫放行或净化的模型提问';

-- 仅回填可确认放行且执行过 Agent 路径的历史。旧 SANITIZE 未记录净化结果，留空避免回放原文。
UPDATE turn t
JOIN turn_diagnostic d ON d.turn_id = t.id AND d.tenant_id = t.tenant_id AND d.session_id = t.session_id
SET t.model_user_message = t.user_message
WHERE t.status = 'SUCCEEDED' AND t.model_calls > 0
  AND JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(d.detail_json), d.detail_json, NULL), '$.guard.action')) = 'PASS';
