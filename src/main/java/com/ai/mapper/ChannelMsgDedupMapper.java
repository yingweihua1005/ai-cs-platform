package com.ai.mapper;

import com.ai.entity.ChannelMsgDedup;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * ChannelMsgDedup 的 MyBatis mapper：只承载单表 CRUD 与 SQL 映射，不含业务语义。
 *
 * <p>业务条件组合（Wrapper 构造、幂等查询等）收在 repository 层，
 * service 只依赖 repository，不直接依赖 mapper（CONSTITUTION §7.1，ArchUnit 门禁校验）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface ChannelMsgDedupMapper extends BaseMapper<ChannelMsgDedup> {
}
