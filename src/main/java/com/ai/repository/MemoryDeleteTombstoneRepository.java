package com.ai.repository;

import com.ai.entity.MemoryDeleteTombstone;
import com.ai.mapper.MemoryDeleteTombstoneMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Repository;

/**
 * 记忆删除墓碑的 repository：承载 tombstone 的业务化数据访问（CONSTITUTION §7.1）。
 *
 * <p>租户条件由 MyBatis-Plus 拦截器注入，本类不手写 tenant_id；调用方（写路径）必须
 * 已设置 TenantContext 身份快照，否则拦截器加 NULL 条件导致漏查。
 *
 * @author ai-cs-platform
 */
@Repository
public class MemoryDeleteTombstoneRepository extends BaseRepository<MemoryDeleteTombstone> {

    /** 构造器：构造器注入 mapper（禁止字段注入）。 */
    public MemoryDeleteTombstoneRepository(MemoryDeleteTombstoneMapper mapper) {
        super(mapper);
    }

    /**
     * 判断某内容是否已被用户删除（墓碑命中）。
     *
     * <p>用 list + isEmpty 而非 exists/getOne：规避 MyBatis-Plus 租户拦截器改写 SQL 时
     * {@code LIMIT} 段可能失效导致 getOne 抛 TooManyResultsException 的隐患（M2 已踩过）。
     * 唯一键保证至多一条。
     *
     * @param contentHash 内容哈希
     * @return true=命中墓碑，调用方应拒写
     */
    public boolean existsByHash(String contentHash) {
        return !list(new LambdaQueryWrapper<MemoryDeleteTombstone>()
                .eq(MemoryDeleteTombstone::getContentHash, contentHash))
                .isEmpty();
    }
}
