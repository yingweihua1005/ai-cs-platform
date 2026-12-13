package com.ai.mapper;

import com.ai.entity.MemoryInjectionTrace;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 注入诊断轨迹的 mapper：只做单表 INSERT/UPDATE，诊断语义在 service 层（CONSTITUTION §7.1）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface MemoryInjectionTraceMapper extends BaseMapper<MemoryInjectionTrace> {
}
