package com.ai.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.common.TenantContext;
import com.ai.entity.Turn;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import java.util.List;
import java.util.UUID;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Repository;

/**
 * TurnRepository CAS 式状态迁移单测（真实 MySQL）。
 *
 * <p><b>为什么用真实 DB 而不是 mock</b>：CAS 的判据全部依赖数据库真实行为——
 * 「WHERE status=? 前置条件生效」（并发迁移互斥）、「affected rows=0 如实返回」、
 * 「LambdaUpdateWrapper 的 set 对 null 显式写 NULL」。mock repository 等于
 * 把被测对象也 mock 掉了。
 *
 * <p><b>最小上下文组装</b>：与 WecomIdentityServiceTest 同一套手工装配模式——
 * MyBatis-Plus + 租户拦截器（与生产 MybatisPlusConfig 同语义）+ 真实本地 MySQL
 * 的 ai_cs_platform 库。测试数据用 UUID 幂等键隔离，tearDown 清理。
 *
 * <p><b>验证的三个核心语义</b>：
 * <ol>
 *   <li>transitionTo：前置状态匹配才迁移，不匹配返回 false（不覆盖并发方的迁移）；</li>
 *   <li>finishWithResult：终态一次写全字段（含 null 显式置 NULL），已终态再收口返回 false；</li>
 * </ol>
 *
 * @author ai-cs-platform
 */
class TurnRepositoryCasTest {

    /** 测试租户 ID：tenant 表里真实存在的「演示租户」（id=1），保证外键语义真实。 */
    private static final Long TENANT_ID = 1L;

    /** 测试用户 ID（字符串，turn.user_id 是 VARCHAR）。 */
    private static final String USER_ID = "cas-test-user";

    private static final String DB_URL =
            "jdbc:mysql://localhost:3306/ai_cs_platform?useUnicode=true&characterEncoding=UTF-8"
                    + "&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";

    private AnnotationConfigApplicationContext ctx;
    private TurnRepository repository;
    /** 本测试创建的 turn 行 ID 列表，tearDown 按 ID 清理。 */
    private final List<Long> createdTurnIds = new java.util.ArrayList<>();

    /**
     * 测试配置：手工装配与生产等价的数据访问栈（拦截器配置复制自生产 MybatisPlusConfig）。
     */
    @TestConfiguration
    @MapperScan(basePackages = "com.ai.mapper",
            sqlSessionFactoryRef = "testSqlSessionFactory",
            annotationClass = org.apache.ibatis.annotations.Mapper.class)
    static class Ctx {

        @Bean
        public javax.sql.DataSource dataSource() {
            return new DriverManagerDataSource(System.getenv().getOrDefault("AICS_IT_DB_URL", DB_URL),
                    System.getenv().getOrDefault("AICS_IT_DB_USER", "root"),
                    System.getenv().getOrDefault("AICS_IT_DB_PASSWORD", "root"));
        }

        /**
         * 与生产 MybatisPlusConfig 相同的租户拦截器：测试同一条 SQL 注入链路。
         */
        @Bean
        public MybatisPlusInterceptor mybatisPlusInterceptor() {
            MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
            interceptor.addInnerInterceptor(new TenantLineInnerInterceptor(new TenantLineHandler() {
                @Override
                public Expression getTenantId() {
                    Long tenantId = TenantContext.currentTenantId();
                    return tenantId == null ? null : new LongValue(tenantId);
                }

                @Override
                public String getTenantIdColumn() {
                    return "tenant_id";
                }

                @Override
                public boolean ignoreTable(String tableName) {
                    return "tenant".equalsIgnoreCase(tableName);
                }
            }));
            return interceptor;
        }

        /**
         * MyBatis-Plus SqlSessionFactory：必须用 MP 的 MybatisSqlSessionFactoryBean
         * （BaseMapper 通用方法由 MP SQL 注入器注册），拦截器挂进插件链。
         */
        @Bean
        public org.apache.ibatis.session.SqlSessionFactory testSqlSessionFactory(
                javax.sql.DataSource dataSource, MybatisPlusInterceptor interceptor) throws Exception {
            com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean factoryBean =
                    new com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(dataSource);
            factoryBean.setPlugins(new org.apache.ibatis.plugin.Interceptor[]{interceptor});
            com.baomidou.mybatisplus.core.config.GlobalConfig globalConfig =
                    new com.baomidou.mybatisplus.core.config.GlobalConfig();
            globalConfig.setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig()
                    .setIdType(com.baomidou.mybatisplus.annotation.IdType.AUTO));
            factoryBean.setGlobalConfig(globalConfig);
            com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                    new com.baomidou.mybatisplus.core.MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            factoryBean.setConfiguration(configuration);
            return factoryBean.getObject();
        }
    }

    /**
     * 建上下文 + 注入租户身份（拦截器从 TenantContext 读租户，与生产执行路径一致）。
     */
    @BeforeEach
    void setUp() {
        ctx = new AnnotationConfigApplicationContext();
        // SessionRepository 也要注册：insertPendingTurn 建隔离 session 用
        ctx.register(Ctx.class, TurnRepository.class, SessionRepository.class);
        ctx.refresh();
        repository = ctx.getBean(TurnRepository.class);
        TenantContext.set(TENANT_ID, USER_ID);
    }

    /**
     * 清理本测试创建的 turn 与 session 行（按登记的 ID），并清 ThreadLocal。
     */
    @AfterEach
    void tearDown() {
        try {
            com.ai.repository.SessionRepository sessionRepository = ctx.getBean(SessionRepository.class);
            for (Long id : createdTurnIds) {
                // 先删 turn 再删所属 session（session 被 turn 引用）
                Turn turn = repository.getById(id);
                repository.removeById(id);
                if (turn != null && turn.getSessionId() != null) {
                    sessionRepository.removeById(turn.getSessionId());
                }
            }
        } finally {
            TenantContext.clear();
            ctx.close();
        }
    }

    /**
     * 插入一条 PENDING 轮次（挂到真实 session 下保证外键语义），登记 ID 供清理。
     *
     * @return 已落库的 PENDING 轮次实体
     */
    private Turn insertPendingTurn() {
        // 先建一个隔离的 session（turn.session_id NOT NULL），tearDown 一并清理
        com.ai.entity.Session session = new com.ai.entity.Session();
        session.setTenantId(TENANT_ID);
        session.setUserId(USER_ID);
        session.setTitle("cas-test");
        session.setStatus("ACTIVE");
        session.setCreatedAt(java.time.LocalDateTime.now());
        session.setUpdatedAt(java.time.LocalDateTime.now());
        com.ai.repository.SessionRepository sessionRepository = ctx.getBean(SessionRepository.class);
        sessionRepository.save(session);

        Turn turn = new Turn();
        turn.setTenantId(TENANT_ID);
        turn.setSessionId(session.getId());
        turn.setUserId(USER_ID);
        turn.setIdempotencyKey("cas-test-" + UUID.randomUUID());
        turn.setUserMessage("cas 测试提问");
        turn.setStatus("PENDING");
        turn.setTraceId("cas-test-trace");
        turn.setCreatedAt(java.time.LocalDateTime.now());
        turn.setUpdatedAt(java.time.LocalDateTime.now());
        repository.save(turn);
        createdTurnIds.add(turn.getId());
        return turn;
    }

    @Test
    @DisplayName("transitionTo：前置状态匹配才迁移，重复迁移被拒")
    void transitionRequiresExpectedStatus() {
        Turn turn = insertPendingTurn();

        // 第一次 PENDING→RUNNING：前置匹配，成功
        assertTrue(repository.transitionTo(turn.getId(), "PENDING", "RUNNING"),
                "PENDING 前置匹配时迁移应成功");
        assertEquals("RUNNING", repository.getById(turn.getId()).getStatus());

        // 第二次再用 PENDING 做前置：实际已是 RUNNING，CAS 拒绝（不覆盖）
        assertFalse(repository.transitionTo(turn.getId(), "PENDING", "RUNNING"),
                "状态已迁移后再用旧前置应返回 false");
        assertEquals("RUNNING", repository.getById(turn.getId()).getStatus(),
                "CAS 拒绝时不得改变当前状态");
    }

    @Test
    @DisplayName("transitionTo：前置不匹配时目标状态也不写入（不产生半迁移）")
    void transitionRejectedLeavesRowUntouched() {
        Turn turn = insertPendingTurn();

        // PENDING 的轮次直接尝试 RUNNING→FAILED：前置不匹配，整体不写
        assertFalse(repository.transitionTo(turn.getId(), "RUNNING", "FAILED"));
        Turn after = repository.getById(turn.getId());
        assertEquals("PENDING", after.getStatus(), "前置不匹配时状态必须保持原样");
        assertNull(after.getFinishedAt(), "前置不匹配时终态时间列不得被写入");
    }

    @Test
    @DisplayName("finishWithResult：终态一次写全字段，null 显式置 NULL")
    void finishWritesAllTerminalFields() {
        Turn turn = insertPendingTurn();
        repository.transitionTo(turn.getId(), "PENDING", "RUNNING");

        boolean ok = repository.finishWithResult(turn.getId(), "RUNNING", "SUCCEEDED",
                "最终答复", null,
                "ORDER", "order-agent", "SO20261209",
                100, 200, 300, 2,
                "[1,2,3]");

        assertTrue(ok, "RUNNING 前置匹配时终态落库应成功");
        Turn after = repository.getById(turn.getId());
        assertEquals("SUCCEEDED", after.getStatus());
        assertEquals("最终答复", after.getAnswer());
        assertEquals("ORDER", after.getIntent());
        assertEquals("order-agent", after.getRoutedAgent());
        assertEquals("SO20261209", after.getSlotOrderNo());
        assertEquals(Integer.valueOf(100), after.getInputTokens());
        assertEquals(Integer.valueOf(200), after.getOutputTokens());
        assertEquals(Integer.valueOf(300), after.getTotalTokens());
        assertEquals(Integer.valueOf(2), after.getModelCalls());
        assertEquals("[1,2,3]", after.getRecalledMemoryIds());
        // errorReason 显式传 null → 归一为空串写入（DDL NOT NULL DEFAULT ''）
        assertEquals("", after.getErrorReason(), "null 的 errorReason 应归一为空串");
        // finished_at 必须落
        org.junit.jupiter.api.Assertions.assertNotNull(after.getFinishedAt());
    }

    /** AT-IR-12/19：在真实数据库验证超期回收，只能收口一次，旧执行者不可再成功。 */
    @Test
    void stalePredecessorIsClosedOnce() {
        Turn turn = insertPendingTurn();
        assertFalse(repository.expireRoute(turn.getId(), 60000L));
        assertTrue(repository.transitionTo(turn.getId(), "PENDING", "RUNNING"));
        assertTrue(repository.update(com.baomidou.mybatisplus.core.toolkit.Wrappers.<Turn>lambdaUpdate().eq(Turn::getId, turn.getId())
                .set(Turn::getUpdatedAt, java.time.LocalDateTime.now().minusMinutes(2))));
        assertTrue(repository.expireRoute(turn.getId(), 60000L));
        assertFalse(repository.expireRoute(turn.getId(), 60000L));
        assertFalse(repository.transitionTo(turn.getId(), "RUNNING", "SUCCEEDED"));
        assertEquals("FAILED", repository.getById(turn.getId()).getStatus());
    }

    /** AT-IR-10/18/19/22：真实 JSON 列随终态唯一提交，其他用户和迟到提交不可覆盖。 */
    @Test
    void routeSnapshotRequiresSuccessfulTerminalCas() {
        Turn turn = insertPendingTurn();
        long id = turn.getId();
        assertTrue(repository.transitionTo(id, "PENDING", "RUNNING"));
        var catalog = new com.ai.agent.intent.v2.DomainCatalog(com.ai.agent.intent.v2.DomainTestConfig.load());
        var state = new com.ai.agent.intent.v2.RouteSnapshot(2, "ORDER", "orderId", null, 9000L, 0,
                catalog.contract("ORDER"), null);
        assertTrue(repository.finishWithResult(id, "RUNNING", "SUCCEEDED", "请提供要查询的订单号。",
                null, "ORDER", "main", null, 1, 1, 2, 1, null, state.encode()));
        assertFalse(repository.finishWithResult(id, "RUNNING", "FAILED", null,
                "LATE", null, null, null, null, null, null, null, null, null));
        assertNull(repository.previousRoute(TENANT_ID, USER_ID, turn.getSessionId(), id));
        assertNull(repository.previousRoute(TENANT_ID, "other", turn.getSessionId(), id + 1));
        Turn prior = repository.previousRoute(TENANT_ID, USER_ID, turn.getSessionId(), id + 1);
        assertEquals(state, com.ai.agent.intent.v2.RouteSnapshot.decode(prior.getRouteSnapshot(), 1L, catalog));
    }

    @Test
    @DisplayName("finishWithResult：已终态轮次再收口被拒（状态机单向，防覆盖）")
    void finishRejectedOnTerminalTurn() {
        Turn turn = insertPendingTurn();
        repository.transitionTo(turn.getId(), "PENDING", "RUNNING");
        // 先到者收口为 SUCCEEDED
        repository.finishWithResult(turn.getId(), "RUNNING", "SUCCEEDED",
                "第一个收口方", null, null, null, null, null, null, null, null, null);

        // 后到者（模拟并发失败收口）尝试 RUNNING→FAILED：前置已不匹配，被拒
        boolean second = repository.finishWithResult(turn.getId(), "RUNNING", "FAILED",
                "兜底话术", "INTERNAL_ERROR", null, null, null, null, null, null, null, null);
        assertFalse(second, "已终态轮次再收口必须被 CAS 拒绝");

        // 第一个收口方的数据完整保留，未被第二个覆盖
        Turn after = repository.getById(turn.getId());
        assertEquals("SUCCEEDED", after.getStatus(), "先收口的终态不得被覆盖");
        assertEquals("第一个收口方", after.getAnswer(), "先收口的答复不得被覆盖");
    }

    @Test
    @DisplayName("跨租户隔离：其他租户的轮次对本租户不可见（CAS 查不到行）")
    void tenantIsolationHidesOtherTenantRows() {
        Turn turn = insertPendingTurn();
        // 当前租户（TENANT_ID=1）视角：CAS 正常工作
        assertTrue(repository.transitionTo(turn.getId(), "PENDING", "RUNNING"));

        // 切到另一个租户视角：拦截器注入别的 tenant_id，CAS 找不到行，返回 false
        TenantContext.set(999L, "other-tenant");
        try {
            assertFalse(repository.transitionTo(turn.getId(), "RUNNING", "FAILED"),
                    "跨租户 CAS 必须因查不到行而返回 false");
            // 读路径同样不可见——验证 false 的原因是租户隔离而非状态不匹配
            assertEquals(0, repository.list(new LambdaQueryWrapper<Turn>()
                    .eq(Turn::getId, turn.getId())).size(), "跨租户读必须不可见");
        } finally {
            TenantContext.set(TENANT_ID, USER_ID);
        }
    }
}
