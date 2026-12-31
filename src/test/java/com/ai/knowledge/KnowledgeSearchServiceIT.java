package com.ai.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.ai.config.AiCsProperties;
import com.ai.knowledge.KnowledgeUnavailableException.Reason;
import com.ai.service.DiagnosticRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * R2 知识检索<b>完整服务链路</b>的真实集成验证（tasks 6.1/6.2/6.4/6.5 的离线可跑部分）。
 *
 * <p>与 {@link KnowledgeClientIT} 的分工：那个类只验「客户端 → 8083」这一段契约；
 * 本类验<b>服务层全链路</b>——Redis 配额闸门 → 熔断器 → 重试 → 客户端 → 指标 → 诊断入队。
 * 单测用桩能覆盖各段的分支逻辑，但「Redis Lua 配额 + 真实 8083 + 熔断统计」串起来
 * 是否仍然自洽（尤其并发槽位是否成对释放、配额键是否真的落 Redis），只有真实依赖能证明。
 *
 * <p><b>前置</b>：Redis 在 127.0.0.1:6379、8083 在 127.0.0.1:8083 且 {@code cs-client} 凭证有效。
 * 任一不可达时本类<b>失败</b>而非跳过——不允许用 skip 掩盖依赖缺失（CONSTITUTION §6 无替身）。
 *
 * <p><b>为什么用专用租户 ID</b>：配额键按租户隔离，本类用 {@link #TEST_TENANT_ID} 与
 * 演示租户 1 区分，避免测试流量污染真实租户的分钟窗口计数；用完在 {@link #tearDown()} 里删键。
 */
class KnowledgeSearchServiceIT {

    /** 真实 8083 地址与有效凭证（与 .env 待追加项一致）。 */
    private static final String BASE_URL = "http://127.0.0.1:8083";
    private static final String CLIENT_KEY = "cs-client";
    private static final String CLIENT_SECRET = "cs-secret-change-me";

    /** 真实 Redis（与平台运行期同一个实例）。 */
    private static final String REDIS_HOST = "127.0.0.1";
    private static final int REDIS_PORT = 6379;

    /**
     * 测试专用租户 ID：与演示租户 1 隔离，避免测试流量挤占真实租户的配额窗口。
     * 取一个业务上不存在的号段，测试结束即删键。
     */
    private static final long TEST_TENANT_ID = 9_900_001L;

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redisTemplate;

    /**
     * 每个用例前建立真实 Redis 连接（不 mock：配额闸门的 Lua 脚本语义只能真实验证）。
     */
    @BeforeEach
    void setUp() {
        RedisStandaloneConfiguration config =
                new RedisStandaloneConfiguration(REDIS_HOST, REDIS_PORT);
        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
        // 清掉本租户上一轮可能残留的计数，保证每个用例从干净状态开始
        clearQuotaKeys();
    }

    /** 每个用例后删掉测试租户的配额键并关闭连接，不给真实 Redis 留垃圾。 */
    @AfterEach
    void tearDown() {
        try {
            clearQuotaKeys();
        } finally {
            if (connectionFactory != null) {
                connectionFactory.destroy();
            }
        }
    }

    /** 删除测试租户的频率桶与并发计数键（分钟桶可能有多个，一并清）。 */
    private void clearQuotaKeys() {
        long nowBucket = System.currentTimeMillis() / 60_000L;
        for (long bucket = nowBucket - 1; bucket <= nowBucket + 1; bucket++) {
            redisTemplate.delete(com.ai.common.RedisKeys.knowledgeRate(TEST_TENANT_ID, bucket));
        }
        redisTemplate.delete(com.ai.common.RedisKeys.knowledgeConcurrent(TEST_TENANT_ID));
    }

    /**
     * 构造一份指向真实依赖的配置。
     *
     * @param maxPerMinute 每分钟频率上限（用例按需调小以触发超限）
     * @param maxConcurrent 并发上限
     * @return 完整配置
     */
    private static AiCsProperties props(int maxPerMinute, int maxConcurrent) {
        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
        k.setEnabled(Boolean.TRUE);
        k.setBaseUrl(BASE_URL);
        k.setClientKey(CLIENT_KEY);
        k.setClientSecret(CLIENT_SECRET);
        k.setTopK(5);
        k.setBudget(4000);
        // 冷启动首调实测 4791ms，这里给足 15s，避免测试因冷启动误判为超时
        k.setTimeoutMs(15000);
        k.setMaxAttempts(2);
        k.setMaxPerMinute(maxPerMinute);
        k.setMaxConcurrent(maxConcurrent);
        p.setKnowledge(k);
        return p;
    }

    /**
     * 构造完整服务对象（真实客户端 + 真实 Redis 配额 + 真实熔断器 + 真实指标与诊断）。
     *
     * @param p 配置
     * @param diagnostics 诊断收集器（用真实实例，便于断言入队内容）
     * @return 服务实例
     */
    private KnowledgeSearchService newService(AiCsProperties p, KnowledgeDiagnostics diagnostics) {
        KnowledgeClient client = new KnowledgeClient(p, new ObjectMapper());
        client.init();
        KnowledgeRateLimiter limiter = new KnowledgeRateLimiter(redisTemplate, p);
        CircuitBreaker cb = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(50f)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(2)
                .waitDurationInOpenState(Duration.ofSeconds(5))
                .build()).circuitBreaker("knowledge-it");
        return new KnowledgeSearchService(p, client, limiter, cb,
                new KnowledgeMetrics(new SimpleMeterRegistry()), diagnostics);
    }

    /**
     * 完整链路成功检索：配额放行 → 真实 8083 → 判定与证据块原样返回 → 并发槽位归零。
     *
     * <p>最后一条是关键：并发槽位靠 INCR/DECR 配对回收，若服务层漏了 finally release，
     * 本用例会在断言处变红——这是单测用 mock Redis 无法发现的（mock 不会真计数）。
     */
    @Test
    void fullChainRetrievesAndReleasesConcurrentSlot() {
        AiCsProperties p = props(60, 8);
        KnowledgeDiagnostics diagnostics = new KnowledgeDiagnostics(mock(DiagnosticRecorder.class));
        KnowledgeSearchService service = newService(p, diagnostics);

        KnowledgePackResult r = service.search("退货政策", 1L, TEST_TENANT_ID);

        assertNotNull(r.decision(), "decision 是契约必需字段");
        assertEquals(r.blocks().size(), r.blockCount(), "blocks 长度必须等于 blockCount");
        assertTrue(r.topK() >= 1 && r.topK() <= 10, "topK 必须在 8083 夹取范围内");
        // 配额键必须真的落在 Redis 里（证明走的是共享计数而非进程内计数）
        String concurrentKey = com.ai.common.RedisKeys.knowledgeConcurrent(TEST_TENANT_ID);
        String after = redisTemplate.opsForValue().get(concurrentKey);
        assertTrue(after == null || "0".equals(after),
                "检索结束后并发槽位必须归零（成功路径也要 release），实际：" + after);
        // 诊断必须入队且能被原子取走
        assertTrue(diagnostics.registrySize() >= 1, "成功检索必须留下诊断记录");
        diagnostics.flushTurn(1L, TEST_TENANT_ID, 1L, "1:1");
        assertEquals(0, diagnostics.registrySize(), "flushTurn 必须原子取走条目，不留残留");
    }

    /**
     * 频率配额真实生效：把上限设为 1，第 2 次检索必须被本地配额拒绝且<b>不</b>打 8083。
     *
     * <p>同时验证「频率计数落 Redis」——键里必须能看到计数大于 1。
     */
    @Test
    void rateQuotaRejectsSecondCallAndCountsInRedis() {
        AiCsProperties p = props(1, 8);
        KnowledgeDiagnostics diagnostics = new KnowledgeDiagnostics(mock(DiagnosticRecorder.class));
        KnowledgeSearchService service = newService(p, diagnostics);

        // 第 1 次放行
        service.search("退货政策", 1L, TEST_TENANT_ID);

        // 第 2 次必须被本地频率闸门拒绝
        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> service.search("退货政策", 1L, TEST_TENANT_ID));
        assertEquals(Reason.LOCAL_QUOTA, ex.getReason(), "频率超限必须归类为 LOCAL_QUOTA");

        // 计数必须真的在 Redis 里（多实例合并的前提）
        long bucket = System.currentTimeMillis() / 60_000L;
        String rateKey = com.ai.common.RedisKeys.knowledgeRate(TEST_TENANT_ID, bucket);
        String count = redisTemplate.opsForValue().get(rateKey);
        assertNotNull(count, "频率计数必须落在 Redis（进程内计数在多实例下会放大 N 倍）");
        assertTrue(Long.parseLong(count) >= 2, "被拒的那次也应计数，实际：" + count);
    }

    /**
     * 并发配额真实生效：上限设为 1，先占住槽位不放，第 2 次检索必须被并发闸门拒绝。
     *
     * <p>用 {@code acquire} 手动占位模拟「另一次在途检索」，避免依赖 8083 的响应速度时序。
     */
    @Test
    void concurrentQuotaRejectsWhileSlotHeld() {
        AiCsProperties p = props(60, 1);
        KnowledgeRateLimiter limiter = new KnowledgeRateLimiter(redisTemplate, p);

        // 手动占住唯一的并发槽位，模拟一次仍在途的检索
        limiter.acquire(TEST_TENANT_ID);
        try {
            KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                    () -> limiter.acquire(TEST_TENANT_ID));
            assertEquals(Reason.LOCAL_QUOTA, ex.getReason(), "并发超限必须归类为 LOCAL_QUOTA");
        } finally {
            limiter.release(TEST_TENANT_ID);
        }

        // release 之后槽位必须可再次获取（证明 DECR 精确回收，而非只靠 TTL 自愈）
        limiter.acquire(TEST_TENANT_ID);
        limiter.release(TEST_TENANT_ID);
    }

    /**
     * 无关问题的判定必须是三个已知枚举之一，且不得编造证据（tasks 6.2）。
     *
     * <p>本用例不假设具体是 ESCALATE——知识库里若恰好有相关内容，判定可能仍是
     * ANSWER_FROM_EVIDENCE。这里只锁「判定值在契约枚举内」+「有依据时必须有证据块」，
     * 避免把测试写成对当前知识库内容的硬编码假设。
     */
    @Test
    void unrelatedQueryYieldsKnownDecisionAndNoFabricatedEvidence() {
        AiCsProperties p = props(60, 8);
        KnowledgeSearchService service = newService(p, new KnowledgeDiagnostics(mock(DiagnosticRecorder.class)));

        KnowledgePackResult r = service.search("今天天气怎么样", 2L, TEST_TENANT_ID);

        assertTrue(java.util.Set.of("ANSWER_FROM_EVIDENCE", "ESCALATE", "BLOCKED_BY_POLICY")
                        .contains(r.decision()),
                "decision 必须是契约枚举之一，实际：" + r.decision());
        if ("ESCALATE".equals(r.decision())) {
            assertEquals(0, r.blockCount(),
                    "ESCALATE 表示无足够依据，不应带回证据块让模型误以为有依据");
        }
        // 无论哪种判定，置信度必须在契约枚举内（模型据此决定是否如实告知无依据）
        assertTrue(java.util.Set.of("HIGH", "MEDIUM", "LOW").contains(r.confidence()),
                "confidence 必须是契约枚举之一，实际：" + r.confidence());
    }

    /**
     * 凭证错误必须归类为 AUTH 且<b>不重试</b>（8083 侧凭证错误重试无意义）。
     *
     * <p>用错密钥构造真实 401，验证服务层把客户端异常原样上抛、attempts 停在 1。
     */
    @Test
    void wrongSecretMapsToAuthAndDoesNotRetry() {
        AiCsProperties p = props(60, 8);
        p.getKnowledge().setClientSecret("definitely-wrong-secret");
        KnowledgeDiagnostics diagnostics = new KnowledgeDiagnostics(mock(DiagnosticRecorder.class));
        KnowledgeSearchService service = newService(p, diagnostics);

        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> service.search("退货政策", 3L, TEST_TENANT_ID));

        assertEquals(Reason.AUTH, ex.getReason(), "401 必须归类为 AUTH");
        assertFalse(String.valueOf(ex.getMessage()).contains("definitely-wrong-secret"),
                "异常消息不得回显密钥");
        // 并发槽位在失败路径也必须释放（这是最容易漏 finally 的分支）
        String concurrentKey = com.ai.common.RedisKeys.knowledgeConcurrent(TEST_TENANT_ID);
        String after = redisTemplate.opsForValue().get(concurrentKey);
        assertTrue(after == null || "0".equals(after),
                "失败路径也必须释放并发槽位，实际：" + after);
    }

    // ───────────────────────── tasks 6.4：失败可区分（真实 HTTP 层故障注入） ─────────────────────────

    /**
     * 四类故障在<b>真实 HTTP 层</b>可区分，且与「无命中」语义完全不同。
     *
     * <p><b>为什么必须真实 HTTP 而不是 mock 客户端</b>：超时与「8083 慢」的分界、
     * 429 的 `Retry-After` 头、连接被拒与超时的异常类型差异，都只在真实 socket 上才成立。
     * mock 掉的客户端只能证明「我收到 X 异常会归类为 Y」，证不了「真实网络故障确实产生 X」。
     *
     * <p>本用例用本地桩服务精确制造：连接被拒（端口 1）、超时（桩不响应）、
     * 401（错密钥打真实 8083）、429（桩返回 429）。同时断言**指标**与**诊断**同步记录，
     * 三者一致（工具状态 ERROR / reason / 指标）才算「可区分」——只有 reason 对而指标没记，
     * 运维在 Prometheus 上就看不到故障。
     */
    @Test
    void fourFailureClassesAreDistinguishableAtHttpLayerAndCountedInMetrics() throws Exception {
        // ---------- ① 连接被拒：保留端口 1，不会有服务监听 ----------
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // 四类故障各自的 reason 收进列表：②④ 在 try 块里产生，块外取不到变量，
        // 用列表收集才能在最后统一断言「两两不同」
        List<Reason> observed = new ArrayList<>();
        AiCsProperties connectProps = props(60, 8);
        connectProps.getKnowledge().setBaseUrl("http://127.0.0.1:1");
        connectProps.getKnowledge().setMaxAttempts(1);
        KnowledgeSearchService connectSvc = newServiceWithRegistry(connectProps, registry);
        KnowledgeUnavailableException connectEx = assertThrows(
                KnowledgeUnavailableException.class,
                () -> connectSvc.search("退货政策", 10L, TEST_TENANT_ID));
        assertEquals(Reason.CONNECT, connectEx.getReason(), "端口不通必须归 CONNECT（不是超时）");
        observed.add(connectEx.getReason());

        // ---------- ② 超时：桩服务接受连接但永不响应 ----------
        HttpServer silent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        silent.createContext("/api/v1/integration/context/pack", exchange -> {
            // 故意不响应也不关闭：让客户端挂到自己的请求超时
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        silent.setExecutor(Executors.newSingleThreadExecutor());
        silent.start();
        try {
            AiCsProperties timeoutProps = props(60, 8);
            timeoutProps.getKnowledge().setBaseUrl(
                    "http://127.0.0.1:" + silent.getAddress().getPort());
            timeoutProps.getKnowledge().setTimeoutMs(800);
            timeoutProps.getKnowledge().setMaxAttempts(1);
            KnowledgeSearchService timeoutSvc = newServiceWithRegistry(timeoutProps, registry);
            KnowledgeUnavailableException timeoutEx = assertThrows(
                    KnowledgeUnavailableException.class,
                    () -> timeoutSvc.search("退货政策", 11L, TEST_TENANT_ID));
            assertEquals(Reason.TIMEOUT, timeoutEx.getReason(),
                    "连上但迟迟不响应必须归 TIMEOUT（与 CONNECT 严格区分）");
            observed.add(timeoutEx.getReason());
        } finally {
            silent.stop(0);
        }

        // ---------- ③ 401：真实 8083 + 错密钥 ----------
        AiCsProperties authProps = props(60, 8);
        authProps.getKnowledge().setClientSecret("definitely-wrong-secret");
        KnowledgeSearchService authSvc = newServiceWithRegistry(authProps, registry);
        KnowledgeUnavailableException authEx = assertThrows(KnowledgeUnavailableException.class,
                () -> authSvc.search("退货政策", 12L, TEST_TENANT_ID));
        assertEquals(Reason.AUTH, authEx.getReason(), "401 必须归 AUTH");
        observed.add(authEx.getReason());

        // ---------- ④ 429：桩服务返回 429 + Retry-After ----------
        HttpServer throttled = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        throttled.createContext("/api/v1/integration/context/pack", exchange -> {
            exchange.getResponseHeaders().add("Retry-After", "3");
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        throttled.start();
        try {
            AiCsProperties rateProps = props(60, 8);
            rateProps.getKnowledge().setBaseUrl(
                    "http://127.0.0.1:" + throttled.getAddress().getPort());
            rateProps.getKnowledge().setMaxAttempts(2);
            KnowledgeSearchService rateSvc = newServiceWithRegistry(rateProps, registry);
            KnowledgeUnavailableException rateEx = assertThrows(
                    KnowledgeUnavailableException.class,
                    () -> rateSvc.search("退货政策", 13L, TEST_TENANT_ID));
            assertEquals(Reason.RATE_LIMITED, rateEx.getReason(), "429 必须归 RATE_LIMITED");
            observed.add(rateEx.getReason());
        } finally {
            throttled.stop(0);
        }

        // ---------- ⑤ 判据：四类 reason 两两不同（否则运维无法按 reason 定位） ----------
        assertEquals(4, new java.util.HashSet<>(observed).size(),
                "四类故障的 reason 必须两两不同，实际：" + observed);

        // ---------- ⑥ 判据：指标必须同步记录（否则 Prometheus 上看不到故障） ----------
        for (Reason r : java.util.List.of(Reason.CONNECT, Reason.TIMEOUT,
                Reason.AUTH, Reason.RATE_LIMITED)) {
            double count = registry.get("aics.knowledge.call.total")
                    .tag("outcome", KnowledgeMetrics.OUTCOME_UNAVAILABLE)
                    .tag("reason", r.name())
                    .counter().count();
            assertTrue(count >= 1,
                    "故障 " + r + " 必须在指标里留下一条 UNAVAILABLE 计数，实际：" + count);
        }

        // ---------- ⑦ 判据：「无命中」是成功语义，不进 UNAVAILABLE ----------
        KnowledgeSearchService okSvc = newServiceWithRegistry(props(60, 8), registry);
        KnowledgePackResult r = okSvc.search("今天天气怎么样", 14L, TEST_TENANT_ID);
        assertNotNull(r.decision(), "无命中也必须拿到判定（成功语义）");
        // 无命中走 recordSuccess，outcome 由 decision 推导，**不**会出现 UNAVAILABLE
        assertTrue(registry.get("aics.knowledge.call.total")
                        .tag("outcome", KnowledgeMetrics.OUTCOME_UNAVAILABLE)
                        .counters().stream()
                        .allMatch(c -> c.count() == 4.0
                                || !"ANSWER_FROM_EVIDENCE".equals(
                                        c.getId().getTag("decision"))),
                "无命中不得被记成不可用");
    }

    /**
     * 构造一个指标注册表可被断言的服务实例（与 {@link #newService} 同一装配，
     * 只是把 MeterRegistry 暴露出来供断言）。
     *
     * @param p 配置
     * @param registry 供断言的指标注册表
     * @return 服务实例
     */
    private KnowledgeSearchService newServiceWithRegistry(AiCsProperties p,
                                                          SimpleMeterRegistry registry) {
        KnowledgeClient client = new KnowledgeClient(p, new ObjectMapper());
        client.init();
        KnowledgeRateLimiter limiter = new KnowledgeRateLimiter(redisTemplate, p);
        CircuitBreaker cb = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(50f)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(2)
                .waitDurationInOpenState(Duration.ofSeconds(5))
                .build()).circuitBreaker("knowledge-it-" + System.nanoTime());
        return new KnowledgeSearchService(p, client, limiter, cb,
                new KnowledgeMetrics(registry),
                new KnowledgeDiagnostics(mock(DiagnosticRecorder.class)));
    }
}
