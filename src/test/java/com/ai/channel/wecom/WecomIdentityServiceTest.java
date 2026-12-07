package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.common.TenantContext;
import com.ai.entity.ChannelIdentity;
import com.ai.mapper.ChannelIdentityMapper;
import com.ai.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import org.apache.ibatis.plugin.Interceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 企微身份映射服务测试（tasks 7.4，真实 MySQL）。
 *
 * <p><b>为什么用真实 DB 而不是 mock</b>：本任务的判据全部依赖数据库真实行为——
 * 「同一用户在不同群得到不同会话」（映射行的 uk 语义）、「映射唯一约束生效」
 * （uk 冲突回查路径）、「跨实例身份一致」（并发 resolveOrCreate 恰好建一套）。
 * mock 掉 repository 等于把被测对象也 mock 掉了。
 *
 * <p><b>最小上下文组装</b>：不起完整 Spring Boot（需要 MySQL+Redis+Kafka+ES 全家桶），
 * 手工装配 MyBatis-Plus + 租户拦截器 + 事务管理器 + 两个 Repository——与生产
 * MybatisPlusConfig 同一套拦截器语义，连接真实本地 MySQL 的 ai_cs_platform 库。
 * 测试数据用 UUID 前缀隔离，不污染真实数据。
 *
 * <p><b>TenantContext 纪律</b>：与生产渠道路径一致——测试里显式 set/clear 身份，
 * 验证「租户拦截器从 TenantContext 注入条件」这条真实链路。
 *
 * @author ai-cs-platform
 */
class WecomIdentityServiceTest {

    /** 测试租户 ID：tenant 表里真实存在的「演示租户」（id=1），保证外键语义真实。 */
    private static final Long TENANT_ID = 1L;

    private static final String DB_URL =
            "jdbc:mysql://localhost:3306/ai_cs_platform?useUnicode=true&characterEncoding=UTF-8"
                    + "&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";

    private org.springframework.context.annotation.AnnotationConfigApplicationContext ctx;
    private WecomIdentityService service;
    private com.ai.repository.ChannelIdentityRepository identityRepository;
    private com.ai.repository.PlatformUserRepository platformUserRepository;
    private com.ai.repository.ChannelUserBindingRepository bindingRepository;

    /**
     * 测试配置：手工装配与生产等价的数据访问栈。
     *
     * <p>拦截器配置复制自生产 MybatisPlusConfig（租户条件从 TenantContext 注入）；
     * 数据源用 DriverManagerDataSource 直连本地 MySQL（测试并发度低，无需连接池）。
     *
     * <p>@MapperScan 必须挂在<b>被注册进上下文的配置类</b>上（MapperScannerRegistrar
     * 是 ImportBeanDefinitionRegistrar，只在被注册的类上生效）——挂在测试类上无效，
     * 因为测试类本身不会被注册为 bean。故放在 Ctx 上而不是 WecomIdentityServiceTest 上。
     */
    @TestConfiguration
    // 与 Spring Boot 自动配置一致用 CGLIB（spring.aop.proxy-target-class 默认 true）：
    // Repository 继承 IRepository 接口，JDK 代理会变成接口的代理，按具体类注入会失败。
    @EnableTransactionManagement(proxyTargetClass = true)
    @MapperScan(basePackages = "com.ai.mapper",
            sqlSessionFactoryRef = "testSqlSessionFactory",
            annotationClass = org.apache.ibatis.annotations.Mapper.class)
    static class Ctx {

        @Bean
        public javax.sql.DataSource dataSource() {
            return new DriverManagerDataSource(DB_URL, "root", "root");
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
                    // 与生产白名单一致：session 表也带 tenant_id，不在白名单
                    return "tenant".equalsIgnoreCase(tableName);
                }
            }));
            return interceptor;
        }

        /**
         * MyBatis-Plus SqlSessionFactory：必须用 MP 的 MybatisSqlSessionFactoryBean
         * （而非原生 SqlSessionFactoryBean）——BaseMapper 的通用方法（selectList/insert…）
         * 是 MP 启动时通过 SQL 注入器动态注册的，原生工厂不会注册这些 statement，
         * 运行时报 Invalid bound statement。拦截器挂进 MP 配置的插件链。
         *
         * <p>类位置注意：MP 3.5.18 里该类在 {@code com.baomidou.mybatisplus.spring}
         * （不在 extension 子包，extension 是 3.5.9 之前的旧位置）。
         */
        @Bean
        public org.apache.ibatis.session.SqlSessionFactory testSqlSessionFactory(
                javax.sql.DataSource dataSource, MybatisPlusInterceptor interceptor) throws Exception {
            com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean factoryBean =
                    new com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(dataSource);
            // 拦截器挂进 MyBatis 插件链（租户条件在 SQL 解析层注入）
            factoryBean.setPlugins(new Interceptor[]{interceptor});
            // 与生产 application.yml 对齐：下划线转驼峰 + 主键自增
            com.baomidou.mybatisplus.core.config.GlobalConfig globalConfig =
                    new com.baomidou.mybatisplus.core.config.GlobalConfig();
            globalConfig.setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig()
                    .setIdType(com.baomidou.mybatisplus.annotation.IdType.AUTO));
            factoryBean.setGlobalConfig(globalConfig);
            // MP 要求自己的 MybatisConfiguration（承载 MP 的 SQL 注入器等扩展），不能用原生 Configuration
            com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                    new com.baomidou.mybatisplus.core.MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            factoryBean.setConfiguration(configuration);
            return factoryBean.getObject();
        }

        @Bean
        public PlatformTransactionManager txManager(javax.sql.DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        /**
         * 渠道配置供给替身：租户 ID 固定为测试租户（真实配置值在启动校验里另行验证）。
         * 不经构造器注入真实 properties，直接覆写取值方法（窄接口的好处：替身极薄）。
         */
        @Bean
        public WecomPropertiesSupplier propertiesSupplier() {
            // 传 null properties 再覆写全部取值方法：替身不读真实配置
            return new WecomPropertiesSupplier(null) {
                @Override
                public Long tenantId() {
                    return TENANT_ID;
                }

                @Override
                public String botId() {
                    return "test-bot";
                }
            };
        }
    }

    @BeforeEach
    void setUp() {
        // AnnotationConfigApplicationContext 直接注册 Ctx（@TestConfiguration 的
        // 「测试成员类自动纳入」只在 SpringBootTest 体系里生效，这里手工装配必须显式注册）
        ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        ctx.register(Ctx.class, WecomIdentityService.class,
                com.ai.repository.ChannelIdentityRepository.class,
                com.ai.repository.SessionRepository.class,
                com.ai.repository.PlatformUserRepository.class,
                com.ai.repository.ChannelUserBindingRepository.class);
        ctx.refresh();
        service = ctx.getBean(WecomIdentityService.class);
        identityRepository = ctx.getBean(com.ai.repository.ChannelIdentityRepository.class);
        platformUserRepository = ctx.getBean(com.ai.repository.PlatformUserRepository.class);
        bindingRepository = ctx.getBean(com.ai.repository.ChannelUserBindingRepository.class);
        // 每个测试开始前注入租户身份：与生产渠道消费路径行为一致（拦截器从这读租户）
        TenantContext.set(TENANT_ID, "test-runner");
    }

    @AfterEach
    void tearDown() {
        // 清理本测试创建的绑定、映射、会话与主账号（按 external_user_id 的 UUID 前缀识别），
        // 并清掉 ThreadLocal 防串扰。user_id 是数字主账号，不能再用字符串前缀定位，
        // 改由映射行的 externalUserId 前缀反查绑定行与主账号再清四张表。
        try {
            List<ChannelIdentity> rows = identityRepository.list(new LambdaQueryWrapper<ChannelIdentity>()
                    .likeRight(ChannelIdentity::getExternalUserId, "itest-"));
            for (ChannelIdentity row : rows) {
                // 先删绑定：它引用主账号，且一人一号——同一 external 的多条映射共用一个绑定
                com.ai.entity.ChannelUserBinding binding =
                        bindingRepository.find(WecomIdentityService.CHANNEL_WECOM, row.getExternalUserId());
                Long mainUserId = binding != null ? binding.getUserId() : null;
                if (binding != null) {
                    bindingRepository.removeById(binding.getId());
                }
                identityRepository.removeById(row.getId());
                if (row.getSessionId() != null) {
                    ctx.getBean(com.ai.repository.SessionRepository.class).removeById(row.getSessionId());
                }
                if (mainUserId != null) {
                    platformUserRepository.removeById(mainUserId);
                }
            }
        } finally {
            TenantContext.clear();
            ctx.close();
        }
    }

    /** 生成测试用外部用户 ID（UUID 前缀隔离真实数据）。 */
    private String externalUser() {
        return "itest-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    @DisplayName("首次接入自动建号：分配数字主账号 + 建映射 + 建会话")
    void firstAccessCreatesIdentityAndSession() {
        String ext = externalUser();

        WecomIdentityService.ResolvedIdentity r = service.resolveOrCreate(ext, "", "single");

        assertNotNull(r.userId());
        assertTrue(r.userId().matches("\\d+"), "user_id 必须是纯数字平台主账号（查订单/MCP 验签要求）");
        assertNotNull(r.sessionId());

        // 主账号在 platform_user 表真实存在（不是凭空拼的字符串）
        assertNotNull(platformUserRepository.getById(Long.valueOf(r.userId())),
                "主账号必须在 platform_user 表有对应实体行");

        // 映射行真实落库：external_user_id 只存凭证，user_id 存数字主账号
        ChannelIdentity row = identityRepository.getOne(new LambdaQueryWrapper<ChannelIdentity>()
                .eq(ChannelIdentity::getExternalUserId, ext)
                .eq(ChannelIdentity::getExternalChatId, ""));
        assertNotNull(row);
        assertEquals("single", row.getChatType());
        assertEquals(r.userId(), row.getUserId());
        assertEquals(r.sessionId(), row.getSessionId());
        assertEquals(ext, row.getExternalUserId(), "原始凭证必须保持不变");
    }

    @Test
    @DisplayName("同一用户单聊续接同一会话（跨实例身份一致的真实语义）")
    void sameUserSameChatReusesSession() {
        String ext = externalUser();

        WecomIdentityService.ResolvedIdentity first = service.resolveOrCreate(ext, "", "single");
        // 第二次解析（模拟另一实例/另一条消息）：必须命中同一行、同一会话
        WecomIdentityService.ResolvedIdentity second = service.resolveOrCreate(ext, "", "single");

        assertEquals(first.userId(), second.userId());
        assertEquals(first.sessionId(), second.sessionId());
    }

    @Test
    @DisplayName("同一用户在不同群得到不同会话（spec 判据核心）")
    void sameUserDifferentGroupsGetDifferentSessions() {
        String ext = externalUser();

        WecomIdentityService.ResolvedIdentity groupA =
                service.resolveOrCreate(ext, "chat-group-A", "group");
        WecomIdentityService.ResolvedIdentity groupB =
                service.resolveOrCreate(ext, "chat-group-B", "group");
        WecomIdentityService.ResolvedIdentity single =
                service.resolveOrCreate(ext, "", "single");

        // 三个上下文三条独立会话：群 A、群 B、单聊互不串扰
        assertNotEquals(groupA.sessionId(), groupB.sessionId());
        assertNotEquals(groupA.sessionId(), single.sessionId());
        assertNotEquals(groupB.sessionId(), single.sessionId());
        // 内部 userId 相同（同一外部用户）——记忆/配额按人，会话按上下文
        assertEquals(groupA.userId(), groupB.userId());
        assertEquals(groupA.userId(), single.userId());
    }

    @Test
    @DisplayName("并发首次接入：uk 冲突回查，恰好一套身份（映射唯一约束生效）")
    void concurrentFirstAccessResolvesToSingleIdentity() throws Exception {
        String ext = externalUser();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            // 每个线程自带 TenantContext（拦截器从 ThreadLocal 读，线程池里不能共享）
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<WecomIdentityService.ResolvedIdentity>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    TenantContext.set(TENANT_ID, "concurrent-" + Thread.currentThread().getName());
                    ready.countDown();
                    try {
                        go.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    try {
                        return service.resolveOrCreate(ext, "", "single");
                    } finally {
                        TenantContext.clear();
                    }
                }));
            }
            ready.await(5, TimeUnit.SECONDS);
            go.countDown();

            java.util.Set<Long> sessionIds = new java.util.HashSet<>();
            java.util.Set<String> userIds = new java.util.HashSet<>();
            for (Future<WecomIdentityService.ResolvedIdentity> f : futures) {
                WecomIdentityService.ResolvedIdentity r = f.get(10, TimeUnit.SECONDS);
                sessionIds.add(r.sessionId());
                userIds.add(r.userId());
            }
            // 全部线程解析到同一身份：uk 约束 + 冲突回查的真实效果
            assertEquals(1, sessionIds.size(), "并发建号必须收敛到同一会话");
            assertEquals(1, userIds.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("并发跨群首次接入：不同 chat 并发仍收敛到同一个数字主账号（绑定 uk 生效）")
    void concurrentDifferentChatsShareOneMainAccount() throws Exception {
        String ext = externalUser();
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<WecomIdentityService.ResolvedIdentity>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String chatId = "chat-concurrent-" + i;
                futures.add(pool.submit(() -> {
                    TenantContext.set(TENANT_ID, "cross-chat-" + Thread.currentThread().getName());
                    ready.countDown();
                    try {
                        go.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    try {
                        return service.resolveOrCreate(ext, chatId, "group");
                    } finally {
                        TenantContext.clear();
                    }
                }));
            }
            ready.await(5, TimeUnit.SECONDS);
            go.countDown();

            java.util.Set<String> userIds = new java.util.HashSet<>();
            java.util.Set<Long> sessionIds = new java.util.HashSet<>();
            for (Future<WecomIdentityService.ResolvedIdentity> f : futures) {
                WecomIdentityService.ResolvedIdentity r = f.get(10, TimeUnit.SECONDS);
                userIds.add(r.userId());
                sessionIds.add(r.sessionId());
            }
            // 一人一号：不同 chat 并发建会话，但绑定 uk 保证主账号只有一个
            assertEquals(1, userIds.size(), "同一凭证跨群并发必须共用同一平台主账号");
            // 多会话：每个 chat 独立 session，不能因为共用主账号而串会话
            assertEquals(threads, sessionIds.size(), "不同群必须各自独立会话");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("群聊映射行 chat_type=group 落库正确")
    void groupChatTypePersisted() {
        String ext = externalUser();
        service.resolveOrCreate(ext, "chat-g", "group");

        ChannelIdentity row = identityRepository.getOne(new LambdaQueryWrapper<ChannelIdentity>()
                .eq(ChannelIdentity::getExternalUserId, ext)
                .eq(ChannelIdentity::getExternalChatId, "chat-g"));
        assertNotNull(row);
        assertEquals("group", row.getChatType());
    }
}
