package com.ai.mapper;

import com.ai.entity.GuardWordVersion;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * GuardWordVersion 的 MyBatis mapper：只承载单表 CRUD 与 SQL 映射，不含业务语义。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface GuardWordVersionMapper extends BaseMapper<GuardWordVersion> {
}
