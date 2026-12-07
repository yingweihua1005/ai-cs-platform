package com.ai.mapper;

import com.ai.entity.PlatformUser;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * PlatformUser 的 MyBatis mapper：只承载单表 CRUD，不含业务语义。
 *
 * <p>业务条件组合收在 repository 层，service 只依赖 repository
 * （CONSTITUTION §7.1，ArchUnit 门禁校验）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface PlatformUserMapper extends BaseMapper<PlatformUser> {
}
