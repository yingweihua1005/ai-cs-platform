package com.ai.repository;

import com.ai.entity.Session;
import com.ai.mapper.SessionMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * Session 的 repository：介于 service 与 mapper 之间，承载该表的业务化数据访问。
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
public class SessionRepository extends BaseRepository<Session> {

    /**
     * 构造器：注入 Session 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public SessionRepository(SessionMapper mapper) {
        super(mapper);
    }

    /** 短事务串行化同一会话的轮次创建与终态提交，事务内不得调用模型。 */
    public boolean lockOwned(long tenant, String user, long session) {
        return getBaseMapper().selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Session>()
                .select(Session::getId).eq(Session::getTenantId, tenant).eq(Session::getUserId, user)
                .eq(Session::getId, session).last("FOR UPDATE")) != null;
    }

    /**
     * 平台级扫描：空闲超时且仍 ACTIVE 的会话（mapper 层已标注忽略租户拦截器）。
     */
    public List<Session> listIdleActiveSessions(LocalDateTime cutoff, int limit, long minId, String account) {
        return getBaseMapper() instanceof SessionMapper sm
                ? sm.selectIdleActiveSessions(cutoff, limit, minId, account)
                : List.of();
    }

    /**
     * 平台级扫描：待蒸馏的已关闭会话（mapper 层已标注忽略租户拦截器）。
     */
    public List<Session> listDistillCandidates(int maxRetries, LocalDateTime now,
                                               long d1, long d2, long d3, long recheckMs, int limit, long minId, String account) {
        return getBaseMapper() instanceof SessionMapper sm
                ? sm.selectDistillCandidates(maxRetries, now, d1, d2, d3, recheckMs, limit, minId, account)
                : List.of();
    }
}
