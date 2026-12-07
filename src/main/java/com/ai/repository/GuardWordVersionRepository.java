package com.ai.repository;

import com.ai.entity.GuardWordVersion;
import com.ai.mapper.GuardWordVersionMapper;
import org.springframework.stereotype.Repository;

/**
 * GuardWordVersion 的 repository：词库版本审计表的数据访问。
 *
 * <p>继承 {@link BaseRepository} 复用单泛型 CRUD；构造器注入 mapper（禁止字段注入）。
 * 「当前最大版本号」查询收在本类——它是 60s 版本轮询兜底的比较基准。
 *
 * @author ai-cs-platform
 */
@Repository
public class GuardWordVersionRepository extends BaseRepository<GuardWordVersion> {

    /**
     * 构造器：注入 GuardWordVersion 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public GuardWordVersionRepository(GuardWordVersionMapper mapper) {
        super(mapper);
    }
}
