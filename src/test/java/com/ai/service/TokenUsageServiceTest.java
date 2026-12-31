package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ai.channel.RedisTestSupport;
import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.Tenant;
import com.ai.metrics.TokenMetrics;
import com.ai.repository.TenantRepository;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * token 三层账本单测（tasks 3.4，验证 V4 幂等 + V5 并行汇聚的账本层）。
 *
 * <p><b>为什么用真实 Redis</b>：核心逻辑在 Lua 脚本里（幂等 SET NX + 两本账 INCRBY + 明细 RPUSH
 * + 首次设 TTL 的原子性），Mockito mock 掉 RedisTemplate 无法验证脚本语义。复用
 * {@link RedisTestSupport} 直连本地 Redis，不拉 Spring 上下文（避免 MySQL/ES/Kafka 依赖）。
 *
 * <p>用负轮次号和测试专属主体、调用号隔离，仅精确清理本用例的键。
 *
 * @author ai-cs-platform
 */
class TokenUsageServiceTest {

    private static final long TURN_ID = java.util.concurrent.ThreadLocalRandom.current().nextLong(Long.MIN_VALUE, -2L);
    private static final Long TENANT_ID = 1L;
    private static final String USER_ID = "token-test-user-" + TURN_ID;

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redisTemplate;
    private AiCsProperties properties;
    private TenantRepository tenantRepository;
    private TokenMetrics tokenMetrics;
    private TokenUsageService service;

    @BeforeEach
    void setUp() {
        factory = RedisTestSupport.connectionFactory();
        redisTemplate = new StringRedisTemplate(factory);
        properties = new AiCsProperties();
        // 默认配额 100 万，TTL 给测试用短值但仍为正
        properties.getToken().setDailyUserQuota(100);
        properties.getToken().setTurnLedgerTtlSeconds(7200L);
        properties.getToken().setUserLedgerTtlSeconds(93600L);
        properties.getToken().setReplyIdTtlSeconds(86400L);
        tenantRepository = mock(TenantRepository.class);
        tokenMetrics = mock(TokenMetrics.class);
        service = new TokenUsageService(redisTemplate, properties, tenantRepository, tokenMetrics);
        cleanKeys();
    }

    @AfterEach
    void tearDown() {
        cleanKeys();
        factory.destroy();
    }

    /** 禁止扫描并删除公共前缀，同一 Redis 上可能有并发的真实对话。 */
    private void cleanKeys() {
        String day = java.time.LocalDate.now(com.ai.utils.ClockHolder.BUSINESS_ZONE)
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (long turn : new long[]{TURN_ID, TURN_ID + 1}) {
            keys.add(RedisKeys.turnToken(turn));
            keys.add(RedisKeys.turnTokenCalls(turn));
        }
        keys.add(RedisKeys.userTokenDay(TENANT_ID, USER_ID, day));
        for (String id : java.util.List.of("reply-idempotent-1", "branch-order", "branch-weather",
                "reply-ttl", "reply-quota-1", "reply-quota-2")) {
            keys.add(RedisKeys.tokenReplySeen(USER_ID + id));
        }
        redisTemplate.delete(keys);
    }

    /** 在相同前缀写入另一个测试轮次，防止清理逻辑误删并发用户的账本。 */
    @Test
    void cleanupPreservesOtherTurn() {
        String other = RedisKeys.turnToken(TURN_ID + 2);
        assertTrue(Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(other, USER_ID, Duration.ofMinutes(1))));
        try {
            cleanKeys();
            assertEquals(USER_ID, redisTemplate.opsForValue().get(other));
        } finally {
            redisTemplate.delete(other);
        }
    }

    /**
     * V4：同一 replyId 重放两次，两个账本都只累加一次（幂等）。
     */
    @Test
    void sameReplyIdCountedOnce() {
        String replyId = USER_ID + "reply-idempotent-1";
        boolean first = service.record(TURN_ID, TENANT_ID, USER_ID, replyId, 100, 200, 300, "{}");
        boolean second = service.record(TURN_ID, TENANT_ID, USER_ID, replyId, 100, 200, 300, "{}");

        assertTrue(first, "首次调用应计数");
        assertFalse(second, "重放同一 replyId 不应二次计数");

        TokenUsageService.UsageSnapshot snap = service.snapshot(TURN_ID);
        assertEquals(100, snap.inputTokens());
        assertEquals(200, snap.outputTokens());
        assertEquals(300, snap.totalTokens());
        assertEquals(1, snap.modelCalls(), "调用次数只应为 1");
    }

    /**
     * V5 账本层：同一 turnId 不同 replyId 并行累加（模拟混合轮多分支），汇总正确、明细条数对。
     */
    @Test
    void parallelBranchesAccumulateToSameTurn() {
        service.record(TURN_ID, TENANT_ID, USER_ID, USER_ID + "branch-order", 50, 60, 110, "{\"replyId\":\"branch-order\"}");
        service.record(TURN_ID, TENANT_ID, USER_ID, USER_ID + "branch-weather", 40, 50, 90, "{\"replyId\":\"branch-weather\"}");

        TokenUsageService.UsageSnapshot snap = service.snapshot(TURN_ID);
        assertEquals(90, snap.inputTokens(), "两个分支输入累加");
        assertEquals(110, snap.outputTokens(), "两个分支输出累加");
        assertEquals(200, snap.totalTokens(), "两个分支总量累加");
        assertEquals(2, snap.modelCalls());
        assertEquals(2, snap.callDetails().size(), "明细应有两条");
    }

    /**
     * V4 补充：轮账本与用户日账本首次写入都设了 TTL（无 TTL 即内存泄漏，违反工程宪法）。
     */
    @Test
    void ledgersHaveTtl() {
        service.record(TURN_ID, TENANT_ID, USER_ID, USER_ID + "reply-ttl", 10, 20, 30, "{}");
        String day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        String turnKey = com.ai.common.RedisKeys.turnToken(TURN_ID);
        String userKey = com.ai.common.RedisKeys.userTokenDay(TENANT_ID, USER_ID, day);
        assertTrue(redisTemplate.getExpire(turnKey) > 0, "轮账本必须有 TTL");
        assertTrue(redisTemplate.getExpire(userKey) > 0, "用户日账本必须有 TTL");
    }

    /**
     * V3 账本层：用户日额度判定——未超额放行，已用达到额度则拒绝（整轮拒绝，非截断）。
     */
    @Test
    void quotaDecisionAtThreshold() {
        // 租金额度设为 100（setUp），先记 90 token
        service.record(TURN_ID, TENANT_ID, USER_ID, USER_ID + "reply-quota-1", 40, 50, 90, "{}");
        Tenant tenant = new Tenant();
        tenant.setDailyTokenQuota(100);
        when(tenantRepository.getById(any())).thenReturn(tenant);

        TokenUsageService.QuotaDecision below = service.checkUserQuota(TENANT_ID, USER_ID);
        assertTrue(below.allowed(), "已用 90 < 100 应放行");
        assertEquals(90, below.usedToday());
        assertEquals(100, below.quota());

        // 再记 20，累计 110 ≥ 100 → 拒绝
        service.record(TURN_ID + 1, TENANT_ID, USER_ID, USER_ID + "reply-quota-2", 10, 10, 20, "{}");
        TokenUsageService.QuotaDecision over = service.checkUserQuota(TENANT_ID, USER_ID);
        assertFalse(over.allowed(), "已用 110 >= 100 应拒绝");
        assertEquals(110, over.usedToday());
    }

    /**
     * 租户列覆盖：tenant.daily_token_quota 非空时用租户值，不用全局默认。
     */
    @Test
    void tenantQuotaOverridesDefault() {
        Tenant tenant = new Tenant();
        tenant.setDailyTokenQuota(500);
        when(tenantRepository.getById(any())).thenReturn(tenant);
        TokenUsageService.QuotaDecision d = service.checkUserQuota(TENANT_ID, USER_ID);
        assertEquals(500, d.quota(), "租户列应覆盖全局默认 100");
    }

    /**
     * 无租户覆盖时用全局默认（NULL 列）。
     */
    @Test
    void nullTenantQuotaUsesDefault() {
        Tenant tenant = new Tenant();
        tenant.setDailyTokenQuota(null);
        when(tenantRepository.getById(any())).thenReturn(tenant);
        TokenUsageService.QuotaDecision d = service.checkUserQuota(TENANT_ID, USER_ID);
        assertEquals(100, d.quota(), "NULL 应用全局默认");
    }
}
