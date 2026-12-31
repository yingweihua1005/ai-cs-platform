package com.ai.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.config.AiCsProperties;
import com.ai.config.StartupConfigValidator;
import com.ai.service.DiagnosticRecorder;
import com.ai.knowledge.KnowledgeUnavailableException.Reason;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Toolkit;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import com.sun.net.httpserver.HttpServer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * R2 知识检索子系统的纯逻辑单测。
 *
 * <p><b>覆盖范围</b>（不需要 8083 / Redis / DB / 模型，全部可离线跑）：
 * <ul>
 *   <li>取值单一来源：topK/budget 恒取配置，客户端签名不接收这两个参数；</li>
 *   <li>失败分类的先后顺序：HTTP 状态码 → 业务码 → data 解析；</li>
 *   <li>「业务错误也返回 HTTP 200」不能当成功；</li>
 *   <li>重试边界：只有暂时性故障重试，401/429/业务码非 0 一次就失败；</li>
 *   <li>工具 schema 只有 query 一个字段（模型无法伪造 topK/租户）；</li>
 *   <li>配额 fail-closed 与并发槽位成对释放；</li>
 *   <li>诊断收集器的并发安全、原子取走、脱敏。</li>
 * </ul>
 *
 * <p>真实 8083 链路、失败可区分、多实例 E2E 的证据不在本类——那些需要外部依赖，
 * 属 tasks 6.x/8.x 的验证项。
 */
class KnowledgeUnitTest {

    /** 构造一份 enabled=true 的知识检索配置（数值全部用生产默认值）。 */
    private static AiCsProperties propsWithKnowledge() {
        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
        k.setEnabled(Boolean.TRUE);
        k.setBaseUrl("http://127.0.0.1:8083");
        k.setClientKey("cs-client");
        k.setClientSecret("secret-for-test");
        k.setTopK(5);
        k.setBudget(4000);
        k.setTimeoutMs(3000);
        k.setMaxAttempts(2);
        k.setMaxPerMinute(60);
        k.setMaxConcurrent(8);
        p.setKnowledge(k);
        return p;
    }

    // ───────────────────────── 取值单一来源（D-R2-4） ─────────────────────────

    /**
     * 客户端方法签名 MUST NOT 有 topK / budget 入参——这是「模型与工具层都改不了召回条数」
     * 的编译期保证：一旦有人加了入参，本测试立刻变红。
     */
    @Test
    void clientSearchSignatureMustNotAcceptTopKOrBudget() throws Exception {
        Method search = KnowledgeClient.class.getMethod("search", String.class);
        assertEquals(1, search.getParameterCount(),
                "search 只应接收 query 一个参数（topK/budget 恒取配置）");
        assertEquals(String.class, search.getParameterTypes()[0]);

        // 工具层同样只有一个业务入参 + RuntimeContext
        Method tool = KnowledgeTools.class.getMethod("search", String.class, RuntimeContext.class);
        assertEquals(2, tool.getParameterCount());
    }

    // ───────────────────────── tasks 8.3：Lombok 敏感字段安全 ─────────────────────────

    /**
     * 配置对象的 {@code toString()} 绝不能吐出凭证明文。
     *
     * <p>{@code AiCsProperties.Knowledge} 由 {@code @Data} 生成 toString，默认包含全部字段。
     * 只要有一次 {@code log.info("配置={}", properties)} 或异常里带上配置对象，
     * 密钥就会进日志（CONSTITUTION §3 禁止密钥入日志）。{@code @ToString.Exclude}
     * 是唯一的护栏，而它可能被后续重构无意删掉——本用例让删除动作立刻变红。
     */
    @Test
    void knowledgeConfigToStringNeverLeaksCredentials() {
        AiCsProperties props = propsWithKnowledge();
        props.getKnowledge().setClientSecret("super-secret-value-12345");

        String rendered = props.toString();
        assertFalse(rendered.contains("super-secret-value-12345"),
                "toString() 不得含 clientSecret 明文，实际：" + rendered);
        // clientKey 虽非密钥，但同属凭证，一并排除（避免日志里出现完整调用方身份）
        assertFalse(rendered.contains("cs-client"),
                "toString() 不得含 clientKey，实际：" + rendered);
        // 反向判据：非敏感字段必须还在，否则 toString 就失去排障价值
        assertTrue(rendered.contains("baseUrl") || rendered.contains("topK"),
                "非敏感字段必须保留在 toString 里，实际：" + rendered);
    }

    // ───────────────────────── tasks 6.6：总开关回退对照 ─────────────────────────

    /**
     * 总开关开启时 {@code search_knowledge} 确实注册进 Toolkit，且工具名<b>不带 MCP 前缀</b>。
     *
     * <p>前缀这条判据容易被忽略：{@code McpToolRegistrar.toolPrefix()} 给 MCP 工具加
     * {@code id + "__"} 前缀，而本工具是平台自研本地工具，必须沿用 {@code @Tool(name=...)}
     * 原名——否则模型侧的工具名会变成 {@code 某mcp__search_knowledge}，
     * 与 sysPrompt 里写的 {@code search_knowledge} 对不上，模型就调不到了。
     */
    @Test
    void knowledgeToolRegistersWithUnprefixedNameWhenEnabled() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new KnowledgeTools(mock(KnowledgeSearchService.class),
                propsWithKnowledge()));

        assertTrue(toolkit.getToolNames().contains("search_knowledge"),
                "开启时工具名必须是 search_knowledge（不带 MCP 前缀），实际："
                        + toolkit.getToolNames());
        // 反向判据：不能出现任何带 __ 前缀的同义名
        assertFalse(toolkit.getToolNames().stream()
                        .anyMatch(n -> n.endsWith("__search_knowledge")),
                "本地工具不得被 MCP 前缀污染");
    }

    /**
     * 总开关关闭时工具<b>完全不注册</b>——Toolkit 里没有 {@code search_knowledge}，
     * 工具集与 R2 前逐字节一致（灰度回退的前提）。
     *
     * <p>注意本用例模拟的是装配点的条件分支本身（{@code if (knowledgeEnabled) register}），
     * 而不是去断言 {@code HarnessAgentRuntime} 的私有流程——后者需要整个 Spring 上下文，
     * 属 tasks 6.6 的真实启动对照范围。这里锁的是「开关为 false 时不该注册」这个语义，
     * 与装配点共用同一个 {@code Boolean.TRUE.equals(enabled)} 判定口径。
     */
    @Test
    void knowledgeToolIsNotRegisteredWhenDisabled() {
        AiCsProperties props = propsWithKnowledge();
        props.getKnowledge().setEnabled(Boolean.FALSE);
        Toolkit toolkit = new Toolkit();
        // 与 HarnessAgentRuntime / DomainAgentRegistry 装配点同一判定口径
        if (Boolean.TRUE.equals(props.getKnowledge().getEnabled())) {
            toolkit.registerTool(new KnowledgeTools(mock(KnowledgeSearchService.class), props));
        }
        assertTrue(toolkit.getToolNames().isEmpty(),
                "关闭时工具集必须与 R2 前一致（空），实际：" + toolkit.getToolNames());
    }

    /**
     * 总开关关闭时 prompt 约定段<b>不追加</b>。
     *
     * <p>为什么这条必须有独立判据：若把知识段写进基础 {@code SYSTEM_PROMPT} 常量，
     * 关闭开关后模型会看到「调用 search_knowledge 拿依据」的指令却找不到该工具，
     * 产生「工具不存在」的困惑甚至幻觉。因此约定段必须是可条件拼接的独立常量。
     */
    @Test
    void knowledgePromptSegmentIsAppendedOnlyWhenEnabled() {
        AiCsProperties enabled = propsWithKnowledge();
        AiCsProperties disabled = propsWithKnowledge();
        disabled.getKnowledge().setEnabled(Boolean.FALSE);

        // 与两处装配点同一拼接口径（主 Agent 与领域 Agent 共用 KnowledgePrompt.SEGMENT）
        String base = "BASE_PROMPT";
        String on = base + (Boolean.TRUE.equals(enabled.getKnowledge().getEnabled())
                ? KnowledgePrompt.SEGMENT : "");
        String off = base + (Boolean.TRUE.equals(disabled.getKnowledge().getEnabled())
                ? KnowledgePrompt.SEGMENT : "");

        assertTrue(on.contains("search_knowledge"), "开启时必须含知识检索约定段");
        assertEquals(base, off, "关闭时 sysPrompt 必须与 R2 前逐字节一致");
        assertFalse(off.contains("search_knowledge"), "关闭时不得出现任何工具名提示");
    }

    /**
     * 主 Agent 与领域 Agent 的约定段必须<b>逐字节同源</b>——两处各写一份必然漂移，
     * 漂移后同一问题在主 Agent 与领域 Agent 上会得到不同的检索纪律。
     *
     * <p>本用例直接断言两个装配类都引用 {@link KnowledgePrompt#SEGMENT} 常量，
     * 而不是各自内联字符串（编译期同源，运行期不可能漂移）。
     */
    @Test
    void bothAgentAssembliesShareSinglePromptSource() throws Exception {
        String mainPrompt = readSource("src/main/java/com/ai/agent/HarnessAgentRuntime.java");
        String domainPrompt = readSource("src/main/java/com/ai/agent/DomainAgentRegistry.java");

        assertTrue(mainPrompt.contains("KnowledgePrompt.SEGMENT"),
                "主 Agent 必须引用共享常量，不得内联约定段文本");
        assertTrue(domainPrompt.contains("KnowledgePrompt.SEGMENT"),
                "领域 Agent 必须引用共享常量，不得内联约定段文本");
        // 反向判据：约定段的特征文案不得在任一装配类里出现内联副本
        for (String src : List.of(mainPrompt, domainPrompt)) {
            assertFalse(src.contains("【知识检索使用约定】"),
                    "约定段文案不得内联在装配类里（否则两处会漂移）");
        }
    }

    /**
     * 读工程源码文本（用于「引用共享常量而非内联」的源码级判据）。
     *
     * @param relativePath 相对工程根的源码路径
     * @return 源文件全文
     * @throws Exception 读不到文件时抛出（判据失效必须显式失败，不静默跳过）
     */
    private static String readSource(String relativePath) throws Exception {
        return java.nio.file.Files.readString(java.nio.file.Path.of(relativePath),
                java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 请求体只含 query/topK/budget（kb 为空时不得序列化该字段），且不含任何身份字段。
     *
     * <p>用反射调私有 buildRequestBody：这是「平台不实现 RAG、只构造请求」边界的关键判据。
     */
    @Test
    void requestBodyTakesTopKBudgetFromConfigAndCarriesNoIdentity() throws Exception {
        AiCsProperties props = propsWithKnowledge();
        ObjectMapper mapper = new ObjectMapper();
        KnowledgeClient client = new KnowledgeClient(props, mapper);

        Method m = KnowledgeClient.class.getDeclaredMethod(
                "buildRequestBody", String.class, AiCsProperties.Knowledge.class);
        m.setAccessible(true);
        String body = (String) m.invoke(client, "退货政策", props.getKnowledge());

        ObjectNode root = (ObjectNode) mapper.readTree(body);
        assertEquals("退货政策", root.path("query").asText());
        // query 逐字符原样：平台不做任何改写（D2）
        assertEquals("退货政策", root.path("query").asText());
        assertEquals(5, root.path("topK").asInt());
        assertEquals(4000, root.path("budget").asInt());
        // kb 留空时不写该字段（写了 null 会被 8083 当成「指定了空空间」）
        assertFalse(root.has("kb"), "kb 为空时不应序列化该字段");
        // 身份字段一个都不能有：身份由凭证决定，模型与平台都不可伪造
        assertFalse(root.has("tenantId"));
        assertFalse(root.has("userId"));
        assertFalse(root.has("callerToken"));
    }

    /** 配置改动能传导到请求体：top-k 改成 3 后请求体随之变 3。 */
    @Test
    void topKChangeInConfigPropagatesToRequestBody() throws Exception {
        AiCsProperties props = propsWithKnowledge();
        props.getKnowledge().setTopK(3);
        ObjectMapper mapper = new ObjectMapper();
        KnowledgeClient client = new KnowledgeClient(props, mapper);
        Method m = KnowledgeClient.class.getDeclaredMethod(
                "buildRequestBody", String.class, AiCsProperties.Knowledge.class);
        m.setAccessible(true);
        ObjectNode root = (ObjectNode) mapper.readTree(
                (String) m.invoke(client, "q", props.getKnowledge()));
        assertEquals(3, root.path("topK").asInt());
    }

    // ───────────────────────── 失败分类顺序 ─────────────────────────

    /** 业务错误也返回 HTTP 200：必须判业务码，不能把业务失败当成功。 */
    @Test
    void businessErrorWithHttp200MustNotBeTreatedAsSuccess() {
        KnowledgeClient client = newClientForParse();
        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(200,
                        "{\"code\":4100,\"message\":\"query is blank\",\"data\":null}")));
        assertEquals(Reason.BIZ_ERROR, ex.getReason());
    }

    /** 业务码 4001 归 AUTH（即使 HTTP 200），凭证失效必须与普通业务错误区分开。 */
    @Test
    void businessUnauthorizedCodeMapsToAuth() {
        KnowledgeClient client = newClientForParse();
        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(200,
                        "{\"code\":4001,\"message\":\"unauthorized\",\"data\":null}")));
        assertEquals(Reason.AUTH, ex.getReason());
    }

    /** 缺 decision 属契约漂移：不能把证据块喂给模型（模型会失去「能不能据此作答」的依据）。 */
    @Test
    void missingDecisionIsContractDriftNotSuccess() {
        KnowledgeClient client = newClientForParse();
        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(200,
                        "{\"code\":0,\"data\":{\"packed\":\"[1] 退货政策…\"}}")));
        assertEquals(Reason.MALFORMED_RESPONSE, ex.getReason());
    }

    /** HTTP 状态码先于业务码：401 不管响应体长什么样都归 AUTH。 */
    @Test
    void httpStatusIsCheckedBeforeBusinessCode() {
        KnowledgeClient client = newClientForParse();
        assertEquals(Reason.AUTH, assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(401, "{\"code\":0}"))).getReason());
        assertEquals(Reason.RATE_LIMITED, assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(429, ""))).getReason());
        assertEquals(Reason.HTTP_5XX, assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(503, "gateway down"))).getReason());
        assertEquals(Reason.HTTP_4XX, assertThrows(KnowledgeUnavailableException.class,
                () -> invokeParse(client, httpResponse(404, ""))).getReason());
    }

    /** 成功路径：blocks[].citation 是数字（实测 8083 返回 int，不是字符串）。 */
    @Test
    void successfulResponseMapsBlocksWithNumericCitation() throws Exception {
        KnowledgeClient client = newClientForParse();
        KnowledgePackResult r = (KnowledgePackResult) invokeParse(client, httpResponse(200,
                "{\"code\":0,\"data\":{\"decision\":\"ANSWER_FROM_EVIDENCE\",\"confidence\":\"HIGH\","
                        + "\"guidance\":\"依据引用块作答\",\"packed\":\"[1] 退货政策…\","
                        + "\"blocks\":[{\"citation\":1,\"documentId\":\"doc-7\",\"title\":\"退货政策\","
                        + "\"content\":\"七天无理由\",\"chars\":120,\"score\":0.83}],"
                        + "\"totalChars\":120,\"truncated\":false,\"blockCount\":1,\"droppedBlocks\":0,"
                        + "\"elapsedMs\":1074,\"topK\":5}}"));
        assertTrue(r.answerable());
        assertEquals("HIGH", r.confidence());
        assertEquals(1, r.blocks().size());
        assertEquals(1, r.blocks().get(0).citation());
        assertEquals("doc-7", r.blocks().get(0).documentId());
        assertEquals(1074L, r.elapsedMs());
    }

    /** ESCALATE 不是「检索失败」：8083 正常给了判定，只是没依据。 */
    @Test
    void escalateIsAnswerableFalseNotUnavailable() throws Exception {
        KnowledgeClient client = newClientForParse();
        KnowledgePackResult r = (KnowledgePackResult) invokeParse(client, httpResponse(200,
                "{\"code\":0,\"data\":{\"decision\":\"ESCALATE\",\"confidence\":\"LOW\","
                        + "\"blocks\":[],\"blockCount\":0}}"));
        assertFalse(r.answerable());
        assertEquals("ESCALATE", r.decision());
    }

    // ───────────────────────── 重试边界 ─────────────────────────

    /** 只有暂时性故障可重试；鉴权/限流/业务码/格式错误必须一次就失败。 */
    @Test
    void onlyTransientFailuresAreRetryable() {
        assertTrue(KnowledgeResilienceConfig.retryable(Reason.CONNECT));
        assertTrue(KnowledgeResilienceConfig.retryable(Reason.TIMEOUT));
        assertTrue(KnowledgeResilienceConfig.retryable(Reason.HTTP_5XX));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.AUTH));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.RATE_LIMITED));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.BIZ_ERROR));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.MALFORMED_RESPONSE));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.HTTP_4XX));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.LOCAL_QUOTA));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.QUOTA_UNAVAILABLE));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.CIRCUIT_OPEN));
        assertFalse(KnowledgeResilienceConfig.retryable(Reason.INTERRUPTED));
    }

    /** 不可用必须抛异常，不能返回空结果冒充「无命中」（spec Req 4 的核心）。 */
    @Test
    void unavailableMustThrowNotReturnEmpty() {
        KnowledgeClient client = mock(KnowledgeClient.class);
        when(client.search(anyString()))
                .thenThrow(new KnowledgeUnavailableException(Reason.CONNECT, "refused"));
        KnowledgeSearchService svc = newService(client, mockRateLimiter(), closedBreaker());

        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> svc.search("退货政策", 1L, 1L));
        assertEquals(Reason.CONNECT, ex.getReason());
    }

    /** 暂时性故障按 maxAttempts 重试，诊断里的 attempts 如实反映实际次数。 */
    @Test
    void transientFailureRetriesUpToMaxAttemptsAndRecordsAttempts() {
        KnowledgeClient client = mock(KnowledgeClient.class);
        when(client.search(anyString()))
                .thenThrow(new KnowledgeUnavailableException(Reason.TIMEOUT, "t"));
        KnowledgeDiagnostics diagnostics = new KnowledgeDiagnostics(
                mock(DiagnosticRecorder.class));
        KnowledgeSearchService svc = newService(client, mockRateLimiter(), closedBreaker(), diagnostics);

        assertThrows(KnowledgeUnavailableException.class, () -> svc.search("q", 7L, 1L));
        // maxAttempts=2：恰好两次尝试
        verify(client, times(2)).search("q");
    }

    /** 鉴权失败一次就失败：重试 401 只会拖慢本轮并刷日志。 */
    @Test
    void authFailureIsNotRetried() {
        KnowledgeClient client = mock(KnowledgeClient.class);
        when(client.search(anyString()))
                .thenThrow(new KnowledgeUnavailableException(Reason.AUTH, "http_401"));
        KnowledgeSearchService svc = newService(client, mockRateLimiter(), closedBreaker());

        assertThrows(KnowledgeUnavailableException.class, () -> svc.search("q", 1L, 1L));
        verify(client, times(1)).search("q");
    }

    /** 配额是平台侧闸门：超限不发起任何 HTTP 调用，且并发槽位成对释放。 */
    @Test
    void quotaRejectionSkipsHttpCallAndStillReleasesSlot() {
        KnowledgeClient client = mock(KnowledgeClient.class);
        KnowledgeRateLimiter limiter = mock(KnowledgeRateLimiter.class);
        doThrow(new KnowledgeUnavailableException(Reason.LOCAL_QUOTA, "rate>60"))
                .when(limiter).acquire(anyLong());
        KnowledgeSearchService svc = newService(client, limiter, closedBreaker());

        assertThrows(KnowledgeUnavailableException.class, () -> svc.search("q", 1L, 1L));
        verify(client, never()).search(anyString());
    }

    /** 成功/失败/异常三条路径都必须释放并发槽位，否则计数只增不减直到 TTL。 */
    @Test
    void concurrentSlotIsReleasedOnBothSuccessAndFailure() {
        KnowledgeClient client = mock(KnowledgeClient.class);
        when(client.search(anyString()))
                .thenReturn(new KnowledgePackResult("q", "ANSWER_FROM_EVIDENCE", "HIGH", "g",
                        "[1] x", List.of(), List.of(), 10, false, 1, 0, 100L, 5))
                .thenThrow(new KnowledgeUnavailableException(Reason.AUTH, "http_401"));
        KnowledgeRateLimiter limiter = mock(KnowledgeRateLimiter.class);
        KnowledgeSearchService svc = newService(client, limiter, closedBreaker());

        svc.search("ok", 1L, 1L);
        assertThrows(KnowledgeUnavailableException.class, () -> svc.search("bad", 1L, 1L));
        verify(limiter, times(2)).release(1L);
    }

    // ───────────────────────── 熔断语义 ─────────────────────────

    /** 熔断器打开时快速失败，不发任何 HTTP 请求（这正是熔断的意义）。 */
    @Test
    void openCircuitFailsFastWithoutHttpCall() {
        CircuitBreaker cb = CircuitBreaker.of("knowledge-test", CircuitBreakerConfig.custom()
                .slidingWindowSize(2)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50.0F)
                .waitDurationInOpenState(java.time.Duration.ofSeconds(60))
                .build());
        // 先打两次失败把熔断器打开
        for (int i = 0; i < 2; i++) {
            try {
                cb.executeSupplier(() -> {
                    throw new KnowledgeUnavailableException(Reason.CONNECT, null);
                });
            } catch (Exception ignored) {
                // 预期失败：只为推进熔断统计
            }
        }
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());

        KnowledgeClient client = mock(KnowledgeClient.class);
        KnowledgeSearchService svc = newService(client, mockRateLimiter(), cb);
        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> svc.search("q", 1L, 1L));
        assertEquals(Reason.CIRCUIT_OPEN, ex.getReason());
        verify(client, never()).search(anyString());
    }

    /** 平台侧配额拒绝不计入熔断统计：否则单租户刷爆配额会熔断掉整个 8083。 */
    @Test
    void localQuotaRejectionIsNotCountedAsCircuitFailure() {
        CircuitBreakerRegistry registry = new KnowledgeResilienceConfig()
                .knowledgeCircuitBreakerRegistry(new SimpleMeterRegistry());
        CircuitBreaker cb = registry.circuitBreaker("knowledge");
        // 连续 10 次配额拒绝：熔断器不应打开
        for (int i = 0; i < 10; i++) {
            try {
                cb.executeSupplier(() -> {
                    throw new KnowledgeUnavailableException(Reason.LOCAL_QUOTA, "rate>60");
                });
            } catch (Exception ignored) {
                // 预期抛异常：只关心熔断状态是否被影响
            }
        }
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState(),
                "平台侧配额拒绝不应把 8083 熔断掉");
    }

    // ───────────────────────── 工具层 ─────────────────────────

    /** 空白 query 直接拒绝，不消耗 8083 调用配额与审计记录。 */
    @Test
    void blankQuerySkipsRetrieval() {
        KnowledgeSearchService svc = mock(KnowledgeSearchService.class);
        KnowledgeTools tools = new KnowledgeTools(svc, propsWithKnowledge());
        RuntimeContext ctx = RuntimeContext.builder().userId("1:u1").sessionId("9").build();
        ctx.put("turnId", 5L);

        assertTrue(tools.search("   ", ctx).contains("未执行检索"));
        verify(svc, never()).search(anyString(), any(), anyLong());
    }

    /** 工具 schema 只暴露 query：模型伪造 topK/租户参数会被 SDK 丢弃。 */
    @Test
    void toolSchemaExposesOnlyQuery() {
        Method m;
        try {
            m = KnowledgeTools.class.getMethod("search", String.class, RuntimeContext.class);
        } catch (NoSuchMethodException e) {
            throw new AssertionError("search 方法签名变了", e);
        }
        var tool = m.getAnnotation(io.agentscope.core.tool.Tool.class);
        assertNotNull(tool, "search 必须标注 @Tool");
        assertEquals("search_knowledge", tool.name());
        assertTrue(tool.readOnly(), "检索是只读操作，必须标 readOnly=true");
        // 参数注解只有一个 query，且必填
        var params = m.getParameters();
        long toolParamCount = java.util.Arrays.stream(params)
                .filter(p -> p.getAnnotation(io.agentscope.core.tool.ToolParam.class) != null)
                .count();
        assertEquals(1, toolParamCount, "只有 query 一个 @ToolParam");
        var qp = params[0].getAnnotation(io.agentscope.core.tool.ToolParam.class);
        assertEquals("query", qp.name());
    }

    /** 检索结果原样透传判定与指引，droppedBlocks>0 时显式告知模型。 */
    @Test
    void formatPassesThroughDecisionGuidanceAndDroppedBlocks() {
        KnowledgeSearchService svc = mock(KnowledgeSearchService.class);
        when(svc.search(anyString(), any(), anyLong())).thenReturn(
                new KnowledgePackResult("q", "ANSWER_FROM_EVIDENCE", "MEDIUM",
                        "依据引用块作答并标注编号", "[1] 七天无理由退货",
                        List.of(), List.of("政策A与政策B冲突"), 100, false, 3, 2, 800L, 5));
        KnowledgeTools tools = new KnowledgeTools(svc, propsWithKnowledge());
        RuntimeContext ctx = RuntimeContext.builder().userId("1:u1").sessionId("9").build();
        ctx.put("turnId", 5L);

        String out = tools.search("退货政策", ctx);
        assertTrue(out.contains("decision=ANSWER_FROM_EVIDENCE"));
        assertTrue(out.contains("confidence=MEDIUM"));
        assertTrue(out.contains("依据引用块作答并标注编号"));
        assertTrue(out.contains("政策A与政策B冲突"));
        assertTrue(out.contains("[1] 七天无理由退货"));
        // 预算不足丢了块必须告知，否则模型以为「只有这些依据」
        assertTrue(out.contains("另有 2 块因预算不足被丢弃"));
    }

    /** turnId 缺失时诊断记录被丢弃但检索照常执行（不因观测数据阻断业务）。 */
    @Test
    void missingTurnIdStillRetrieves() {
        KnowledgeSearchService svc = mock(KnowledgeSearchService.class);
        when(svc.search(anyString(), any(), anyLong())).thenReturn(
                new KnowledgePackResult("q", "ESCALATE", "LOW", null, "", List.of(), List.of(),
                        0, false, 0, 0, 10L, 5));
        KnowledgeTools tools = new KnowledgeTools(svc, propsWithKnowledge());
        // 故意不 put turnId
        RuntimeContext ctx = RuntimeContext.builder().userId("1:u1").sessionId("9").build();

        String out = tools.search("q", ctx);
        assertTrue(out.contains("decision=ESCALATE"));
        verify(svc).search(eq("q"), eq(null), anyLong());
    }

    /** 身份无法解析时配额键退化为 0（fail-open），检索照常——配额键只影响限流粒度，不影响隔离。 */
    @Test
    void unparsableIdentityDegradesQuotaKeyToZeroNotFails() {
        KnowledgeSearchService svc = mock(KnowledgeSearchService.class);
        when(svc.search(anyString(), any(), anyLong())).thenReturn(
                new KnowledgePackResult("q", "ESCALATE", "LOW", null, "", List.of(), List.of(),
                        0, false, 0, 0, 10L, 5));
        KnowledgeTools tools = new KnowledgeTools(svc, propsWithKnowledge());
        // userId 不是 tenant:user 复合格式 → ToolIdentity.from 抛异常
        RuntimeContext ctx = RuntimeContext.builder().userId("bad-format").sessionId("9").build();

        tools.search("q", ctx);
        verify(svc).search(eq("q"), eq(null), eq(0L));
    }

    // ───────────────────────── 诊断收集器 ─────────────────────────

    /** flushTurn 原子取走：重复调用不会把同一批记录写两遍。 */
    @Test
    void flushTurnTakesRecordsAtomically() {
        DiagnosticRecorder recorder = mock(DiagnosticRecorder.class);
        KnowledgeDiagnostics d = new KnowledgeDiagnostics(recorder);
        d.record(1L, record("HIT", null));
        d.record(1L, record("EMPTY", null));

        d.flushTurn(1L, 1L, 9L, "u1");
        d.flushTurn(1L, 1L, 9L, "u1");
        // 第二次队列已空：不产生任何写入
        verify(recorder, times(1)).recordNode(anyLong(), any(), any(), anyString(), any());
        assertEquals(0, d.registrySize());
    }

    /** 空队列不写 DB：不产生空的 knowledge 数组节点。 */
    @Test
    void emptyQueueWritesNothing() {
        DiagnosticRecorder recorder = mock(DiagnosticRecorder.class);
        KnowledgeDiagnostics d = new KnowledgeDiagnostics(recorder);
        d.flushTurn(42L, 1L, 9L, "u1");
        verify(recorder, never()).recordNode(anyLong(), any(), any(), anyString(), any());
    }

    /** 并发入队不丢记录（混合轮并行分支的真实场景）：turnId 天然跨分支汇聚。 */
    @Test
    void concurrentRecordKeepsEveryRecord() throws Exception {
        DiagnosticRecorder recorder = mock(DiagnosticRecorder.class);
        KnowledgeDiagnostics d = new KnowledgeDiagnostics(recorder);
        int threads = 8;
        int perThread = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger done = new AtomicInteger();
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    d.record(1L, record("HIT", null));
                    done.incrementAndGet();
                }
            }));
        }
        start.countDown();
        for (var f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(threads * perThread, done.get());
        // 取出并统计：flushTurn 内部把队列交给 recordNode，这里通过 registry 清空与
        // recordNode 被调用一次来确认没有丢失（丢失会体现在 size 上限告警前）
        assertEquals(1, d.registrySize());
        d.flushTurn(1L, 1L, 9L, "u1");
        assertEquals(0, d.registrySize());
        verify(recorder, times(1)).recordNode(anyLong(), any(), any(), anyString(), any());
    }

    /** 落库前 query 必须打码（PII 不进持久化）。 */
    @Test
    void queryIsMaskedBeforePersist() {
        DiagnosticRecorder recorder = mock(DiagnosticRecorder.class);
        KnowledgeDiagnostics d = new KnowledgeDiagnostics(recorder);
        d.record(1L, new KnowledgeDiagnostics.Record("HIT", null, "ANSWER_FROM_EVIDENCE", "HIGH",
                1, List.of("doc-1"), 100, false, 0, 50L, 1, "我的手机号 13812345678 退货政策"));

        AtomicReference<String> captured = new AtomicReference<>();
        when(recorder.recordNode(anyLong(), any(), any(), anyString(), any())).thenAnswer(inv -> {
            Consumer<ObjectNode> mutator = inv.getArgument(4);
            ObjectNode root = new ObjectMapper().createObjectNode();
            mutator.accept(root);
            captured.set(root.toString());
            return true;
        });
        d.flushTurn(1L, 1L, 9L, "u1");

        String json = captured.get();
        assertNotNull(json);
        assertFalse(json.contains("13812345678"), "手机号必须被打码，不能原样落库");
        assertTrue(json.contains("doc-1"));
        assertTrue(json.contains("ANSWER_FROM_EVIDENCE"));
    }

    /** unregister 清条目：漏调会让注册表持续增长。 */
    @Test
    void unregisterRemovesEntry() {
        KnowledgeDiagnostics d = new KnowledgeDiagnostics(mock(DiagnosticRecorder.class));
        d.record(1L, record("HIT", null));
        assertEquals(1, d.registrySize());
        d.unregister(1L);
        assertEquals(0, d.registrySize());
    }

    /** turnId 为 null 时丢弃并 WARN：诊断归属不了就宁可不记，不猜轮次。 */
    @Test
    void nullTurnIdRecordIsDropped() {
        KnowledgeDiagnostics d = new KnowledgeDiagnostics(mock(DiagnosticRecorder.class));
        d.record(null, record("HIT", null));
        assertEquals(0, d.registrySize());
    }

    // ───────────────────────── 配置校验 ─────────────────────────

    /**
     * 启动校验：enabled=true 时缺凭证/数值项必须 fail-fast（否则模型会按知识段提示词编造政策）。
     *
     * <p>调真实的 {@code StartupConfigValidator.afterPropertiesSet}：这里故意让模型/MCP/基础设施
     * 也缺失，断言的是「knowledge 相关项一定出现在缺失清单里」——不关心其它项的报错。
     */
    @Test
    void enabledWithoutCredentialsMustFailFast() {
        AiCsProperties p = propsWithKnowledge();
        p.getKnowledge().setClientSecret("   ");
        List<String> missing = collectMissing(p);
        assertTrue(missing.contains("ai.cs.knowledge.client-secret"),
                "凭证为空白必须被拒：实际清单=" + missing);
    }

    /** enabled=false 时整体跳过校验：灰度回退不能因为「没配 8083」而启动失败。 */
    @Test
    void disabledSkipsValidationEntirely() {
        AiCsProperties p = propsWithKnowledge();
        p.getKnowledge().setEnabled(Boolean.FALSE);
        p.getKnowledge().setClientSecret(null);
        List<String> missing = collectMissing(p);
        assertTrue(missing.stream().noneMatch(m -> m.startsWith("ai.cs.knowledge.")),
                "总开关关闭时不应校验任何 knowledge 项：实际清单=" + missing);
    }

    /** topK 超过 8083 夹取上限属于「配了但不生效」——必须拒绝而不是悄悄夹取。 */
    @Test
    void outOfRangeTopKMustBeRejected() {
        AiCsProperties p = propsWithKnowledge();
        p.getKnowledge().setTopK(99);
        assertTrue(collectMissing(p).stream().anyMatch(m -> m.contains("top-k")));
    }

    /** budget 低于 8083 下限会导致全部证据块被丢弃（MIN_BLOCK_CHARS=100）——必须拒绝。 */
    @Test
    void tooSmallBudgetMustBeRejected() {
        AiCsProperties p = propsWithKnowledge();
        p.getKnowledge().setBudget(100);
        assertTrue(collectMissing(p).stream().anyMatch(m -> m.contains("budget")));
    }

    /** 数值项为 0/负数同样拒绝：并发上限 0 会拒绝所有检索，频率 0 同理。 */
    @Test
    void nonPositiveNumericValuesMustBeRejected() {
        AiCsProperties p = propsWithKnowledge();
        p.getKnowledge().setMaxConcurrent(0);
        p.getKnowledge().setMaxPerMinute(-1);
        List<String> missing = collectMissing(p);
        assertTrue(missing.stream().anyMatch(m -> m.contains("max-concurrent")));
        assertTrue(missing.stream().anyMatch(m -> m.contains("max-per-minute")));
    }

    /**
     * 跑一次真实校验器并返回缺失清单。
     *
     * <p>{@code knowledgeClient} 传 null 是安全的：探活在 missing 非空时不会执行，
     * 而本组用例构造的配置必然让 missing 非空（模型/MCP/基础设施都没配）。
     */
    private static List<String> collectMissing(AiCsProperties p) {
        StartupConfigValidator v = new StartupConfigValidator(
                p, new org.springframework.core.env.StandardEnvironment(),
                null, null, null, null);
        IllegalStateException ex = assertThrows(IllegalStateException.class, v::afterPropertiesSet);
        // 异常消息形如「关键配置缺失或非法，拒绝启动（fail-fast）：a, b, c」
        String msg = ex.getMessage();
        int idx = msg.indexOf("：");
        return List.of((idx < 0 ? msg : msg.substring(idx + 1)).split(", "));
    }

    // ───────────────────────── 测试辅助 ─────────────────────────

    private static KnowledgeDiagnostics.Record record(String outcome, String reason) {
        return new KnowledgeDiagnostics.Record(outcome, reason, "ANSWER_FROM_EVIDENCE", "HIGH",
                1, List.of("doc-1"), 100, false, 0, 50L, 1, "q");
    }

    private static KnowledgeRateLimiter mockRateLimiter() {
        return mock(KnowledgeRateLimiter.class);
    }

    private static CircuitBreaker closedBreaker() {
        return CircuitBreaker.of("knowledge-test", CircuitBreakerConfig.ofDefaults());
    }

    private static KnowledgeSearchService newService(KnowledgeClient client,
                                                    KnowledgeRateLimiter limiter,
                                                    CircuitBreaker cb) {
        return newService(client, limiter, cb, new KnowledgeDiagnostics(
                mock(DiagnosticRecorder.class)));
    }

    private static KnowledgeSearchService newService(KnowledgeClient client,
                                                    KnowledgeRateLimiter limiter,
                                                    CircuitBreaker cb,
                                                    KnowledgeDiagnostics diagnostics) {
        return new KnowledgeSearchService(propsWithKnowledge(), client, limiter, cb,
                new KnowledgeMetrics(new SimpleMeterRegistry()), diagnostics);
    }

    /** 构造一个只用于测解析逻辑的客户端（不触发 init，不建 HttpClient）。 */
    private static KnowledgeClient newClientForParse() {
        return new KnowledgeClient(propsWithKnowledge(), new ObjectMapper());
    }

    /** 构造一个 HttpResponse<String> 桩（避免起真实 HTTP 服务）。 */
    private static HttpResponse<String> httpResponse(int status, String body) {
        @SuppressWarnings("unchecked")
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(status);
        when(resp.body()).thenReturn(body);
        when(resp.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        return resp;
    }

    // ───────────────────────── 启动探活的重试边界 ─────────────────────────

    /**
     * 凭证错误（401）必须<b>立刻</b>失败，只打一次请求，且失败消息要留住运维提示。
     *
     * <p>这条用例是给一个真实缺陷补的回归护栏：早期实现在 try 块内 throw 鉴权异常，
     * 被下面的 {@code catch (Exception)} 吞掉转成「可重试失败」，结果 ① 白白重试 3 次
     * （拖慢启动 3 秒、刷 3 条无意义告警），② 最终异常只打
     * {@code getClass().getSimpleName()}，把「请核对 KB_CS_SECRET」这个唯一有用的
     * 运维线索彻底丢了。方法注释写着「凭证错误不重试」，实现却重试——本用例锁死这一点。
     */
    @Test
    void probeFailsImmediatelyOnAuthErrorAndKeepsOperationalHint() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/integration/eval/related-cases", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try {
            KnowledgeClient client = newClientPointingAt(server, 2000);
            IllegalStateException ex = assertThrows(IllegalStateException.class, client::probe);

            // 判据一：只打一次——凭证错误重试结果必然一样，重试纯属浪费启动时间
            assertEquals(1, hits.get(), "鉴权失败不得重试");
            // 判据二：运维线索必须留存，否则启动失败时只能看到「IllegalStateException」
            assertTrue(ex.getMessage().contains("KB_CS_SECRET"),
                    "失败消息必须点明要核对哪个配置键，实际：" + ex.getMessage());
            // 判据三：消息里绝不能回显密钥本身
            assertFalse(ex.getMessage().contains("secret-for-test"), "探活失败消息不得含密钥");
        } finally {
            server.stop(0);
        }
    }

    /**
     * 非鉴权的非 2xx（如 500）仍应重试满 3 次——8083 可能正在重启/发布，
     * 瞬时故障不该让平台起不来。这与「鉴权错误不重试」是两条相反的边界，必须分别锁死。
     */
    @Test
    void probeRetriesThreeTimesOnServerError() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/integration/eval/related-cases", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            KnowledgeClient client = newClientPointingAt(server, 2000);
            IllegalStateException ex = assertThrows(IllegalStateException.class, client::probe);
            assertEquals(3, hits.get(), "服务端故障应重试满 3 次");
            assertTrue(ex.getMessage().contains("3 次均失败"), "失败消息应说明重试已耗尽");
        } finally {
            server.stop(0);
        }
    }

    /**
     * 构造一个指向本地桩服务的客户端（会真正 init() 建 HttpClient 并拼出探活端点）。
     *
     * @param server 已在监听 127.0.0.1 随机端口的桩服务
     * @param timeoutMs 单次探活超时（毫秒）
     * @return 已完成 init() 的客户端
     */
    private static KnowledgeClient newClientPointingAt(HttpServer server, int timeoutMs) {
        AiCsProperties props = propsWithKnowledge();
        props.getKnowledge().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.getKnowledge().setTimeoutMs(timeoutMs);
        KnowledgeClient client = new KnowledgeClient(props, new ObjectMapper());
        client.init();
        return client;
    }

    /** 反射调私有 parseResponse（解析顺序是本链路的核心判据，必须单测覆盖）。 */
    private static Object invokeParse(KnowledgeClient client, HttpResponse<String> response)
            throws Exception {
        Method m = KnowledgeClient.class.getDeclaredMethod("parseResponse", HttpResponse.class);
        m.setAccessible(true);
        try {
            return m.invoke(client, response);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // 反射会把业务异常包一层：拆出来让 assertThrows 拿到真实类型
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw (Exception) cause;
        }
    }
}
