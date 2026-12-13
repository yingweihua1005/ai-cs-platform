package com.ai.repository;

import com.ai.entity.MemoryInjectionTrace;
import com.ai.mapper.MemoryInjectionTraceMapper;
import org.springframework.stereotype.Repository;

/**
 * 注入诊断轨迹的 repository：service 经此访问，不直接碰 mapper。
 *
 * @author ai-cs-platform
 */
@Repository
public class MemoryInjectionTraceRepository extends BaseRepository<MemoryInjectionTrace> {

    /** 构造器注入 mapper。 */
    public MemoryInjectionTraceRepository(MemoryInjectionTraceMapper mapper) {
        super(mapper);
    }
}
