package com.ai.repository;

import com.ai.dto.SessionHistory;
import com.ai.entity.Session;
import com.ai.mapper.SessionMapper;
import com.github.pagehelper.PageHelper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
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

    private static final int PAGE_SIZE = 20;
    private final SessionMapper mapper;

    /**
     * 构造器：注入 Session 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public SessionRepository(SessionMapper mapper) {
        super(mapper);
        this.mapper = mapper;
    }

    /**
     * @param user 已认证用户
     * @param number 合法页号
     * @return 本人的侧栏页，不依赖实例缓存
     */
    public SessionHistory.Page<SessionHistory.Summary> recent(String user, int number) {
        return page(number, () -> mapper.recent(user));
    }

    /**
     * @param user 已认证用户
     * @param sessionId 目标会话
     * @param before 上一页最小轮次号，排他
     * @return 未读范围的第一页
     */
    public SessionHistory.Page<SessionHistory.Message> messages(String user, long sessionId, Long before) {
        return page(1, () -> mapper.messages(user, sessionId, before));
    }

    /**
     * 同步执行分页查询，异常交给全局处理。禁用越界回退末页，避免重复展示。
     * @param number 页码
     * @param select 带稳定排序的查询
     * @return 当前页与分页信息
     */
    private <T> SessionHistory.Page<T> page(int number, Supplier<List<T>> select) {
        try {
            // 当前 JSqlParser 与 PageHelper 自动 count 不兼容，使用原生 offsetPage 多读一行。
            PageHelper.offsetPage((number - 1) * PAGE_SIZE, PAGE_SIZE + 1, false);
            List<T> rows = select.get();
            boolean more = rows.size() > PAGE_SIZE;
            return new SessionHistory.Page<>(new ArrayList<>(rows.subList(0, Math.min(PAGE_SIZE, rows.size()))), more);
        } finally {
            PageHelper.clearPage();
        }
    }

    /**
     * 短事务串行化轮次创建与终态提交，事务内不得调用模型。
     * @param tenant 当前租户
     * @param user 当前用户
     * @param session 目标会话
     * @return 锁内读取的编号和状态，不归属当前主体时返回 null
     */
    public Session lockOwned(long tenant, String user, long session) {
        return getBaseMapper().selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Session>()
                .select(Session::getId, Session::getStatus).eq(Session::getTenantId, tenant).eq(Session::getUserId, user)
                .eq(Session::getId, session).last("FOR UPDATE"));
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

    /** 分页加载当前用户的评价变更。
     * @param user 用户标识
     * @param since 起始毫秒
     * @param number 从一开始的页码
     * @return 带下一页标志的反馈
     */
    public SessionHistory.Page<SessionHistory.Feedback> feedback(String user, long since, int number) {
        return page(number, () -> mapper.feedback(user, since));
    }

}
