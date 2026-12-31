-- 旧轮次不回填，NULL 明确中断上一轮的业务焦点。
ALTER TABLE turn ADD COLUMN route_snapshot JSON NULL COMMENT 'V2 紧邻轮接续状态，仅终态提交';
