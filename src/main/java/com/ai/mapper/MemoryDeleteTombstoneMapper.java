package com.ai.mapper;

import com.ai.entity.MemoryDeleteTombstone;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 记忆删除墓碑的 MyBatis mapper：仅单表 CRUD，不含业务语义（CONSTITUTION §7.1）。
 *
 * <p>业务条件组合（按内容哈希查命中）收在 repository 层。租户条件由 MyBatis-Plus
 * 拦截器在 SQL 层统一注入。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface MemoryDeleteTombstoneMapper extends BaseMapper<MemoryDeleteTombstone> {
}
