ALTER TABLE eval_trial
 ADD COLUMN terminal_status VARCHAR(24) NULL COMMENT '与轮次终态同一事务写入，未终结为空',
 ADD COLUMN terminal_at DATETIME(3) NULL COMMENT '业务终态时间 UTC，与签发时间分开',
 ADD COLUMN terminal_facts MEDIUMBLOB NULL COMMENT '待封存事实，不含问答原文，签发后清空',
 ADD COLUMN admitted_build CHAR(64) NULL COMMENT '受理时构建摘要',
 ADD COLUMN admitted_environment VARCHAR(64) NULL COMMENT '受理环境';
