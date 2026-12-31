package com.ai.agent.memory;

import com.ai.config.AiCsProperties;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

/**
 * 调用前输入 token 准入中间件（2026-12-12 修复 9）：短期记忆防线的最后一道闸。
 *
 * <p><b>为什么挂在 {@code onReasoning}</b>：这是 SDK 唯一在调用模型<b>之前</b>、且已经把
 * system prompt、会话历史、本轮问题、工具定义全部组装好（即 {@link ReasoningInput}）的拦截点。
 * 只有在这里计数，口径才与模型实际收到的输入一致——应用层的压缩/恢复预算只管「历史那一段」，
 * 覆盖不到 system、本轮问题和工具定义。
 *
 * <p><b>order=0 的意义</b>：SDK 语义是 order 越大越外层、越先执行（见 design-context-memory §7.2.1）。
 * 本中间件取 <b>0</b>，比 SDK 应急兜底 hook(1) 还内层、全链最后执行——确保看到的是
 * 恢复(5) → 压缩(4) → 召回(3) → 摘要(2) 全部注入完毕后的<b>最终输入</b>，不会漏算任何一段。
 *
 * <p><b>fail-closed</b>：整包输入超过 {@code ai.cs.token.max-input-tokens} 时返回错误流、
 * <b>不调用 {@code next}</b>，因此绝不会把超限输入发给模型（避免 context-length 错误已经产生费用）。
 * 未配置上限（null）时完全透传，保持既有行为，便于灰度。
 *
 * <p><b>多实例</b>：计数是纯本地计算，同一份输入在任意 Pod 得到相同结果，无需共享状态或锁；
 * 配置启动期注入、不随请求变化。无 ThreadLocal 状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
public class InputTokenBudgetMiddleware implements MiddlewareBase {

    /** 工具定义估算：每个字符按 1 token 上界计（UTF-16 码元数），宁可高估不低估。 */
    private static final int TOOL_CHAR_TOKEN_UPPER_BOUND = 1;

    private final AiCsProperties.Token properties;
    private final Counter rejectedCounter;

    /**
     * 构造器：注入 token 配置与拒绝计数器。
     *
     * @param properties  token 配置（maxInputTokens 为 null 时禁用准入）
     * @param meterRegistry 指标注册表，用于 rejected 计数
     */
    public InputTokenBudgetMiddleware(AiCsProperties.Token properties, MeterRegistry meterRegistry) {
        this.properties = properties;
        this.rejectedCounter = meterRegistry.counter("aics.token.input.rejected");
    }

    /**
     * 在模型推理前对<b>完整输入</b>做 token 准入；超限则 fail-closed 返回错误流。
     *
     * <p>计数 = messages（system + 历史 + 本轮，用 SDK 同款 TokenCounterUtil）+ tools 定义估算。
     * 输出预留不在这里扣：输出上限由模型侧 maxCompletionTokens 独立控制，配置 maxInputTokens 时
     * 应自行留出余量（见 yml 注释）。
     *
     * @param agent    SDK Agent 实例，本中间件不修改
     * @param context  本轮运行时上下文，仅用于日志定位会话
     * @param input    已组装好的完整推理输入
     * @param next     调用链下一处理器；仅在未超限时调用
     * @return 未超限为 next 的结果流；超限为携带 InputTokenBudgetExceededException 的错误流
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        Integer max = properties.getMaxInputTokens();
        if (max == null || max <= 0) {
            // 未配置：透传，保持灰度前行为不变
            return next.apply(input);
        }
        int messageTokens = TokenCounterUtil.calculateToken(input.messages());
        int toolTokens = estimateToolTokens(input.tools());
        int total = messageTokens + toolTokens;
        com.ai.diagnostic.TurnTrace.from(context).child("BUDGET", "模型输入预算")
                .attr("input", total).attr("limit", max)
                .finish(total > max ? "FAILED" : "OK", total > max ? "超过输入上限" : "预算内");
        if (total > max) {
            String sessionId = context != null ? context.getSessionId() : "default";
            rejectedCounter.increment();
            // Flux.error 而非同步抛：Reactive 链里同步异常可能被包装成 onErrorDropped，
            // Flux.error 保证错误沿流传播到 streamAgent 的 catch → failTurn 收口为失败轮次。
            log.warn("输入 token 超预算，fail-closed 拒绝本轮模型调用：session={} actual={} "
                            + "(messages={} tools={}) limit={}",
                    sessionId, total, messageTokens, toolTokens, max);
            return Flux.error(new InputTokenBudgetExceededException(total, max));
        }
        return next.apply(input);
    }

    /**
     * order=0：比 SDK 应急兜底 hook(1) 更内层、全链最后执行，看到所有注入后的最终输入。
     *
     * @return 中间件优先级 0
     */
    @Override
    public int order() {
        return 0;
    }

    /**
     * 估算工具定义占用的 token（保守上界）。
     *
     * <p>SDK 的 TokenCounterUtil 只计 Msg，不计 ToolSchema；本工程工具定义来自真实 tools/list，
     * 按 name + description + parameters/outputSchema 的序列化字符数保守估算，宁可高估以免漏放。
     *
     * @param tools 工具定义列表，可为 null
     * @return 估算 token 数
     */
    private int estimateToolTokens(List<ToolSchema> tools) {
        if (tools == null || tools.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (ToolSchema tool : tools) {
            int chars = 0;
            chars += nullToEmpty(tool.getName()).length();
            chars += nullToEmpty(tool.getDescription()).length();
            chars += String.valueOf(tool.getParameters()).length();
            if (tool.getOutputSchema() != null) {
                chars += String.valueOf(tool.getOutputSchema()).length();
            }
            total += chars * TOOL_CHAR_TOKEN_UPPER_BOUND;
        }
        return total;
    }

    /** null 安全转空串，供工具字段拼接。 */
    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
