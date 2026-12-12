package com.ai.mapper;

import com.ai.entity.MemoryDeleteAudit;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 记忆删除审计的 MyBatis mapper：仅单表 INSERT/查询，不含业务语义（CONSTITUTION §7.1）。
 *
 * <p>本表 append-only：业务代码只 INSERT 与查询，不提供 UPDATE/DELETE 路径。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface MemoryDeleteAuditMapper extends BaseMapper<MemoryDeleteAudit> {
}
