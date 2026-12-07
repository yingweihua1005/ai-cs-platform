package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.ai.common.TenantContext;
import com.ai.entity.ChannelFeedback;
import com.ai.entity.ChannelMsgDedup;
import com.ai.mapper.ChannelFeedbackMapper;
import com.ai.mapper.ChannelMsgDedupMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import org.apache.ibatis.plugin.Interceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 企微反馈落库真实链路测试（tasks 7.10，真实 MySQL）。
 *
 * <p><b>为什么需要独立于单元测试的 DB 测试</b>：两条判据依赖数据库真实行为——
 * ①「tenant_id 由租户拦截器从 TenantContext 自动注入」（生产渠道路径不显式
 * setTenantId，若拦截器没生效会直接报 tenant_id 无默认值错误）；②
 * 「uk(feedback_id) 冲突幂等吞掉」（重复反馈不重复落库）。mock 测不出这两条。
 *
 * <p>装配模式复制自 {@link WecomIdentityServiceTest}：最小上下文 + 真实本地
 * MySQL（ai_cs_platform 库）+ 与生产一致的租户拦截器。测试数据 UUID 隔离，
 * 每次清理。
 *
 * @author ai-cs-platform
 */
class WecomFeedbackProcessorDbTest {

    /** 测试租户：tenant 表真实存在的演示租户（id=1）。 */
    private static final Long TENANT_ID = 1L;

    private static final String DB_URL =
            "jdbc:mysql://localhost:3306/ai_cs_platform?useUnicode=true&characterEncoding=UTF-8"
                    + "&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";

    private org.springframework.context.annotation.AnnotationConfigApplicationContext ctx;
    private WecomFeedbackProcessor processor;
    private ChannelFeedbackMapper feedbackMapper;
    private ChannelMsgDedupMapper dedupMapper;

    /**
     * 测试配置：与生产 MybatisPlusConfig 同语义的数据访问栈。
     */
    @TestConfiguration
    @EnableTransactionManagement
    @MapperScan(basePackages = "com.ai.mapper",
            sqlSessionFactoryRef = "testSqlSessionFactory",
            annotationClass = org.apache.ibatis.annotations.Mapper.class)
    static class Ctx {

        @Bean
        public javax.sql.DataSource dataSource() {
            return new DriverManagerDataSource(DB_URL, "root", "root");
        }

        /**
         * 与生产 MybatisPlusConfig 相同的租户拦截器。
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
                @SuppressWarnings("unused")
                public String getTenantIdColumn() {
                    return "tenant_id";
                }

                @Override
                public boolean ignoreTable(String tableName) {
                    // 与生产白名单一致
                    return "tenant".equalsIgnoreCase(tableName);
                }
            }));
            return interceptor;
        }

        /**
         * MP SqlSessionFactory（必须用 MP 的工厂，理由见 WecomIdentityServiceTest）。
         */
        @Bean
        public org.apache.ibatis.session.SqlSessionFactory testSqlSessionFactory(
                javax.sql.DataSource dataSource, MybatisPlusInterceptor interceptor) throws Exception {
            com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean factoryBean =
                    new com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(dataSource);
            factoryBean.setPlugins(new Interceptor[]{interceptor});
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

        @Bean
        public PlatformTransactionManager txManager(javax.sql.DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }
    }

    @BeforeEach
    void setUp() {
        ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        ctx.register(Ctx.class, WecomFeedbackProcessor.class,
                com.ai.repository.ChannelFeedbackRepository.class,
                com.ai.repository.ChannelMsgDedupRepository.class,
                WecomFeedbackProcessor.ChannelMsgDedupCompensator.class);
        ctx.refresh();
        processor = ctx.getBean(WecomFeedbackProcessor.class);
        feedbackMapper = ctx.getBean(ChannelFeedbackMapper.class);
        dedupMapper = ctx.getBean(ChannelMsgDedupMapper.class);
        // 与生产渠道事件路径一致：租户身份在处理器外部设置（InboundProcessor 注入）
        TenantContext.set(TENANT_ID, "test-runner");
    }

    @AfterEach
    void tearDown() {
        // 清理本测试的反馈与去重行（专属 turn_id 测试段 990000+ 识别），最后清 ThreadLocal。
        // 注意 feedback id 是生产格式 fb-{纯数字}（parseTurnId 只认数字），
        // 不能用 "fb-xxx" 字符串前缀做清理标识
        try {
            List<ChannelFeedback> feedbacks = feedbackMapper.selectList(
                    new LambdaQueryWrapper<ChannelFeedback>()
                            .gt(ChannelFeedback::getTurnId, 990000L));
            for (ChannelFeedback f : feedbacks) {
                feedbackMapper.deleteById(f.getId());
            }
            List<ChannelMsgDedup> dedups = dedupMapper.selectList(
                    new LambdaQueryWrapper<ChannelMsgDedup>()
                            .likeRight(ChannelMsgDedup::getMsgId, "event-dbtest-%"));
            for (ChannelMsgDedup d : dedups) {
                dedupMapper.deleteById(d.getId());
            }
        } finally {
            TenantContext.clear();
            ctx.close();
        }
    }

    /** 协议标准反馈帧。 */
    private static String feedbackFrame(String msgid, String feedbackId, int type) {
        return """
                {"cmd":"aibot_event_callback","headers":{"req_id":"REQ-1"},
                 "body":{"msgid":"%s","msgtype":"event",
                         "event":{"eventtype":"feedback_event",
                                  "feedback_event":{"id":"%s","type":%d,"content":"来自 DB 测试"}}}}
                """.formatted(msgid, feedbackId, type);
    }

    @Test
    @DisplayName("真实落库：tenant_id 由拦截器注入，turnId 从 fb-{id} 反查")
    void realSaveWithTenantInjection() {
        // feedback id 用生产格式 fb-{纯数字}：parseTurnId 只认 fb- 后跟数字
        // （fb-dbtest-42 这类会被「外来 id 拒收」防线正确拦下——单元测试已验证）
        long turnId = 990042L;
        String fid = "fb-" + turnId;

        processor.handle(parse(feedbackFrame("dbtest-" + UUID.randomUUID(), fid, 2)));

        List<ChannelFeedback> rows = feedbackMapper.selectList(
                new LambdaQueryWrapper<ChannelFeedback>()
                        .eq(ChannelFeedback::getFeedbackId, fid));
        assertEquals(1, rows.size(), "反馈应恰好落库一行");
        ChannelFeedback row = rows.get(0);
        assertEquals(TENANT_ID, row.getTenantId(), "tenant_id 必须由租户拦截器自动注入");
        assertEquals(turnId, row.getTurnId(), "turnId 从 feedback id 反查");
        assertEquals("dislike", row.getRating());
        assertEquals("来自 DB 测试", row.getComment());
        assertNotNull(row.getCreatedAt());
    }

    @Test
    @DisplayName("重复反馈幂等：同 feedbackId 二次投递不产生第二行（uk 冲突吞掉）")
    void duplicateFeedbackIdIdempotent() {
        long turnId = 990100L;
        String fid = "fb-" + turnId;
        String msgid = "dbtest-" + UUID.randomUUID();

        processor.handle(parse(feedbackFrame(msgid, fid, 1)));
        // 同一 feedbackId、不同 msgid（模拟去重未覆盖的极端时序：同轮反馈重推）
        processor.handle(parse(feedbackFrame("dbtest-" + UUID.randomUUID(), fid, 1)));

        List<ChannelFeedback> rows = feedbackMapper.selectList(
                new LambdaQueryWrapper<ChannelFeedback>()
                        .eq(ChannelFeedback::getFeedbackId, fid));
        assertEquals(1, rows.size(), "uk(feedback_id) 幂等：只落一行");
    }

    @Test
    @DisplayName("事件 msgid 去重走真实去重表：重复投递第二次不再触达落库")
    void eventMsgidDedupViaRealTable() {
        String msgid = "dbtest-" + UUID.randomUUID();
        String fid = "fb-990200";

        processor.handle(parse(feedbackFrame(msgid, fid, 3)));
        // 同 msgid 重投（at-least-once）：去重表 uk 冲突 → 直接丢弃
        processor.handle(parse(feedbackFrame(msgid, fid, 3)));

        List<ChannelMsgDedup> dedups = dedupMapper.selectList(
                new LambdaQueryWrapper<ChannelMsgDedup>()
                        .eq(ChannelMsgDedup::getMsgId, "event-" + msgid));
        assertEquals(1, dedups.size(), "去重表只记一行");
        List<ChannelFeedback> rows = feedbackMapper.selectList(
                new LambdaQueryWrapper<ChannelFeedback>()
                        .eq(ChannelFeedback::getFeedbackId, fid));
        assertEquals(1, rows.size(), "反馈只落一行");
    }

    /**
     * 测试用 JSON 解析辅助。
     */
    private static com.fasterxml.jackson.databind.JsonNode parse(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }
}
