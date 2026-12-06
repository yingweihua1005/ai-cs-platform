package com.ai.repository;

import com.ai.entity.SessionSummary;
import com.ai.mapper.SessionSummaryMapper;
import org.springframework.stereotype.Repository;

/**
 * SessionSummary 的 repository：介于 service 与 mapper 之间，承载该表的业务化数据访问。
 *
 * <p>继承 {@link BaseRepository} 复用单泛型 CRUD；租户条件由 MyBatis-Plus 拦截器
 * 在 SQL 层统一注入，本类不手写 tenant_id 条件（避免重复或漏加）。
 *
 * <p>构造器注入 mapper（禁止字段注入）：显式声明构造器并转发给父类。
 * 需要跨方法复用查询语义时在本类加方法，不让 service 直接拼 Wrapper。
 *
 * @author ai-cs-platform
 */
@Repository
public class SessionSummaryRepository extends BaseRepository<SessionSummary> {

    /**
     * 构造器：注入 SessionSummary 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public SessionSummaryRepository(SessionSummaryMapper mapper) {
        super(mapper);
    }
}
