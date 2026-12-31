package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.agent.HarnessAgentRuntime;
import com.ai.config.AiCsProperties;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.lang.reflect.Field;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * {@code HarnessAgentRuntime.buildModel} 的 ExecutionConfig 接线单测（tasks 3.2/3.3 判据）。
 *
 * <p><b>验证什么</b>：yml 的 timeout-ms / max-retries 真正注入了 SDK 的
 * {@code GenerateOptions.executionConfig}——修复前工程从未设置，SDK 自动落
 * MODEL_DEFAULTS（5 分钟/3 次），配置是摆设。
 *
 * <p><b>怎么读</b>：buildModel 是私有方法且 HarnessAgentRuntime 依赖一串运行时组件
 * （Redis/MCP/模型），整实例构建不现实。用反射直接调 buildModel（同为构建逻辑入口），
 * 再从 OpenAIChatModel 私有字段 configuredOptions 读回 executionConfig 断言——
 * 断言的是<b>最终生效配置</b>，不是构建参数，链路真实。
 *
 * <p>降级链路预算（拍板 D3）一并断言：fallback 小模型应使用 fallbackTimeoutMs/fallbackMaxRetries。
 *
 * @author ai-cs-platform
 */
class ModelExecutionConfigTest {

    /** 与生产 yml 同款的最小端点配置。 */
    private AiCsProperties.Endpoint endpoint(int timeoutMs, int maxRetries) {
        AiCsProperties.Endpoint ep = new AiCsProperties.Endpoint();
        ep.setBaseUrl("http://127.0.0.1:1/v1");
        ep.setModelId("test-model");
        ep.setApiKey("test-key");
        ep.setTimeoutMs(timeoutMs);
        ep.setMaxRetries(maxRetries);
        ep.setMaxCompletionTokens(64);
        return ep;
    }

    /** 最小模型配置：primary 45s/2 重试、small 1.5s/1 重试、fallback 8s/0 重试（拍板 D1/D3）。 */
    private AiCsProperties props() {
        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Model model = new AiCsProperties.Model();
        model.setPrimary(endpoint(45_000, 2));
        model.setSmall(endpoint(1_500, 1));
        model.setFallbackTimeoutMs(8_000);
        model.setFallbackMaxRetries(0);
        model.setDegradeToSmall(true);
        model.setFallbackText("测试兜底");
        p.setModel(model);
        return p;
    }

    /**
     * 调 HarnessAgentRuntime 的私有 buildModel 并读回 OpenAIChatModel 的
     * configuredOptions（SDK 在 build() 里 merge 入的最终生效配置）。
     *
     * <p>HarnessAgentRuntime 是 @RequiredArgsConstructor（21 个 final 字段，R2 新增
     * knowledgeTools），buildModel 只用 properties 一个字段，其余传 null——@PostConstruct
     * 不触发，不建 Redis/MCP 连接，测试可独立运行。字段数量随装配需求变化，
     * 此处按当前构造器补齐 null。
     */
    private GenerateOptions buildOptions(AiCsProperties props, boolean shortBudget) throws Exception {
        HarnessAgentRuntime runtime = new HarnessAgentRuntime(
                props, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
        java.lang.reflect.Method m = HarnessAgentRuntime.class
                .getDeclaredMethod("buildModel", AiCsProperties.Endpoint.class, boolean.class);
        m.setAccessible(true);
        OpenAIChatModel model = (OpenAIChatModel) m.invoke(runtime,
                shortBudget ? props.getModel().getSmall() : props.getModel().getPrimary(), shortBudget);
        Field f = OpenAIChatModel.class.getDeclaredField("configuredOptions");
        f.setAccessible(true);
        return (GenerateOptions) f.get(model);
    }

    @Test
    void primaryShouldCarryEndpointTimeoutAndRetry() throws Exception {
        // 主链路（拍板 D1）：45s 超时、maxRetries=2 → maxAttempts=3（首次 + 2 次重试）
        GenerateOptions options = buildOptions(props(), false);
        ExecutionConfig exec = options.getExecutionConfig();
        assertNotNull(exec, "主链路必须显式携带 ExecutionConfig，不能落 SDK 默认 5 分钟/3 次");
        assertEquals(Duration.ofMillis(45_000), exec.getTimeout());
        assertEquals(3, exec.getMaxAttempts());
        assertNotNull(exec.getRetryOn(), "retryOn 必须显式设置（4xx 不重试语义靠它保证）");
    }

    @Test
    void fallbackShouldCarryShortBudgetZeroRetry() throws Exception {
        // 降级接管（拍板 D3）：8s 单次、0 重试——用户已等完主链路全程，不再叠重试
        GenerateOptions options = buildOptions(props(), true);
        ExecutionConfig exec = options.getExecutionConfig();
        assertNotNull(exec);
        assertEquals(Duration.ofMillis(8_000), exec.getTimeout());
        assertEquals(1, exec.getMaxAttempts());
    }

    @Test
    void backoffShouldBeBounded() throws Exception {
        // 退避写死 1s 起 / 8s 封顶（拍板 D4）：断言上界防止误配成 SDK 默认的 30s
        GenerateOptions options = buildOptions(props(), false);
        ExecutionConfig exec = options.getExecutionConfig();
        assertEquals(Duration.ofSeconds(1), exec.getInitialBackoff());
        assertEquals(Duration.ofSeconds(8), exec.getMaxBackoff());
    }

    @Test
    void retryOnPredicateShouldReject4xxAndAccept5xx() {
        // SDK 原生谓词的 4xx/5xx 语义断言（tasks 3.2 判据"4xx 不重试、5xx 重试"）：
        // 主链路注入的就是这个谓词，语义契约在此固化；端到端取证见 tasks 3.5 mock 验证
        io.agentscope.core.model.transport.HttpTransportException badRequest =
                new io.agentscope.core.model.transport.HttpTransportException(
                        "HTTP 400 model=test", 400, "{\"error\":{\"message\":\"Unsupported parameter\"}}");
        io.agentscope.core.model.transport.HttpTransportException serverError =
                new io.agentscope.core.model.transport.HttpTransportException(
                        "HTTP 503 model=test", 503, "{\"error\":{\"message\":\"upstream overloaded\"}}");
        io.agentscope.core.model.transport.HttpTransportException rateLimit =
                new io.agentscope.core.model.transport.HttpTransportException(
                        "HTTP 429 model=test", 429, "{\"error\":{\"message\":\"rate limited\"}}");
        assertTrue(!ExecutionConfig.RETRYABLE_ERRORS.test(badRequest), "400 参数错误必须不重试");
        assertTrue(ExecutionConfig.RETRYABLE_ERRORS.test(serverError), "5xx 服务端错误必须可重试");
        assertTrue(ExecutionConfig.RETRYABLE_ERRORS.test(rateLimit), "429 限流必须可重试（拍板 D2）");
    }
}
