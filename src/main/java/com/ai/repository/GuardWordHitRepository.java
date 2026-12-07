package com.ai.repository;

import com.ai.entity.GuardWordHit;
import com.ai.mapper.GuardWordHitMapper;
import org.springframework.stereotype.Repository;

/**
 * GuardWordHit 的 repository：词库命中共表的数据访问。
 *
 * <p>继承 {@link BaseRepository} 复用单泛型 CRUD；构造器注入 mapper（禁止字段注入）。
 * 命中记录的批量写入（每轮最多几条，单条 insert 足够）与运营聚合查询的分页读取收在本类；
 * 聚合统计（按类目/词条分组）在 service 层用本类的条件查询 + 内存聚合实现，
 * 避免在本层写自定义 SQL——数据量（每轮命中数条）远未到需要 SQL GROUP BY 的规模。
 *
 * @author ai-cs-platform
 */
@Repository
public class GuardWordHitRepository extends BaseRepository<GuardWordHit> {

    /**
     * 构造器：注入 GuardWordHit 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public GuardWordHitRepository(GuardWordHitMapper mapper) {
        super(mapper);
    }
}
