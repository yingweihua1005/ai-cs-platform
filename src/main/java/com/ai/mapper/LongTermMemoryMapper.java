package com.ai.mapper;

import com.ai.entity.LongTermMemory;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

/**
 * LongTermMemory 的 MyBatis mapper：只承载单表 CRUD 与 SQL 映射，不含业务语义。
 *
 * <p>业务条件组合（Wrapper 构造、幂等查询等）收在 repository 层，
 * service 只依赖 repository，不直接依赖 mapper（CONSTITUTION §7.1，ArchUnit 门禁校验）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface LongTermMemoryMapper extends BaseMapper<LongTermMemory> {

    /**
     * 跨租户扫描待补偿的记忆（M2 补偿任务专用）。
     *
     * <p><b>刻意绕过租户拦截器</b>（{@code @InterceptorIgnore(tenantLine="true")}）：补偿是平台级
     * 后台维护动作，必须扫描所有租户的 PENDING/FAILED 行；若带租户条件，没有请求身份的后台线程
     * 会一条也扫不到。这是唯一允许绕过的方法，普通业务查询一律走拦截器。
     *
     * @param limit 单次扫描上限（有界，防一次拉爆内存）
     * @return 待补偿的条目（按 id 升序，先到先补）
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT id, tenant_id, user_id, content, status, expires_at, embedding_status, "
            + "embedding_model, embedding_attempts, source_turn_id, created_at, updated_at "
            + "FROM long_term_memory WHERE embedding_status IN ('PENDING', 'FAILED') "
            + "AND status = 'ACTIVE' "
            + "ORDER BY id ASC LIMIT #{limit}")
    List<LongTermMemory> selectPendingForCompensation(int limit);
}
