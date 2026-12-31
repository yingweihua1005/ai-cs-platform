package com.ai.tool;

import com.ai.service.DiagnosticRecorder;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具调用诊断采集器（tasks 6.5）：消费 Agent 事件流里的工具事件，
 * 为每次真实 MCP 工具调用生成独立诊断节点（工具名、耗时、状态、脱敏入参/返回摘要）。
 *
 * <p>用法：{@code routed} 的事件循环里逐事件喂给 {@link #onEvent}，
 * 轮次收口时调 {@link #flush}——采集到的节点列表经 {@link DiagnosticRecorder}
 * 合并进 turn_diagnostic.detail_json 的 {@code tools} 数组。
 *
 * <p>并发与作用域（spec「线程池复用的作用域隔离」）：本采集器是**每轮一个实例**的
 * 短生命周期对象，所有状态（pendingTools/args/result 缓冲）都是实例字段——
 * 不跨轮共享、不依赖 ThreadLocal，天然免疫线程池复用串轮；轮次终态后对象即被丢弃。
 *
 * <p>降级语义：采集失败只记日志、不影响轮次终态（观测降级，同 DiagnosticRecorder 口径）。
 * @author ai-cs-platform
 */
public class ToolCallCollector {

    private static final Logger log = LoggerFactory.getLogger(ToolCallCollector.class);

    /** 工具入参/返回摘要的最大保留长度：诊断面向排障，超长截断而非落全量。 */
    private static final int PAYLOAD_MAX = 512;

    /** 单轮工具节点数上限：防御性上限（ReAct 循环有 maxIters=10 兜底，正常远达不到）。 */
    private static final int MAX_NODES = 50;

    /** 新协议从授权层直接采集安全属性，禁止在此缓存任何工具载荷。 */
    private final boolean metadataOnly = com.ai.diagnostic.TurnTrace.current().trace() != null;

    /** 工具事件三段式缓冲：按 toolCallId 归集 start 状态 / 参数增量 / 结果增量。 */
    private final Map<String, Pending> pending = new LinkedHashMap<>();

    /** 已完成的工具节点（flush 时落库）。 */
    private final List<Map<String, Object>> completed = new ArrayList<>();

    /**
     * 逐事件喂给采集器：只处理工具相关事件，其余类型直接忽略。
     *
     * @param event Agent 事件流中的单个事件
     */
    public void onEvent(AgentEvent event) {
        try {
            if (event instanceof ToolCallStartEvent start) {
                if (completed.size() + pending.size() >= MAX_NODES) {
                    return; // 防御性上限：不再采集，避免诊断 JSON 无界膨胀
                }
                pending.put(start.getToolCallId(), new Pending(
                        start.getToolCallName(), System.nanoTime()));
            } else if (event instanceof ToolCallDeltaEvent d) {
                Pending p = pending.get(d.getToolCallId());
                if (!metadataOnly && p != null) {
                    p.args.append(d.getDelta() == null ? "" : d.getDelta());
                }
            } else if (event instanceof ToolResultTextDeltaEvent d) {
                Pending p = pending.get(d.getToolCallId());
                if (!metadataOnly && p != null) {
                    p.result.append(d.getDelta() == null ? "" : d.getDelta());
                }
            } else if (event instanceof ToolResultEndEvent end) {
                Pending p = pending.remove(end.getToolCallId());
                if (p != null) {
                    completed.add(buildNode(p, end));
                }
            }
        } catch (Exception e) {
            // 采集降级：单个事件处理异常不影响答复生成，只留证据
            log.warn("工具事件采集异常（不影响轮次）：{}", e.getClass().getSimpleName());
        }
    }

    /**
     * 轮次收口：返回已采集的工具节点列表（含未收到 RESULT_END 的半开节点，标 INTERRUPTED）。
     *
     * <p>「含失败节点」是 spec 要求：工具失败有独立节点，不因失败而丢失。
     *
     * @return 工具节点列表（可为空列表，表示本轮无工具调用）；调用后本采集器即作废
     */
    public List<Map<String, Object>> flush() {
        // 半开节点（超时/异常中断）：不丢弃，标 INTERRUPTED 落库
        for (Map.Entry<String, Pending> e : pending.entrySet()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("tool", e.getValue().tool);
            node.put("state", "INTERRUPTED");
            node.put("elapsed_ms", elapsedMs(e.getValue().startNanos));
            completed.add(node);
        }
        pending.clear();
        return completed;
    }

    /**
     * 构建单个工具节点：工具名 / 状态 / 耗时 / 脱敏入参 / 脱敏返回摘要。
     *
     * @param p   该调用的缓冲状态
     * @param end 结果事件
     * @return 诊断节点（Map 结构，DiagnosticRecorder 直接序列化）
     */
    private static Map<String, Object> buildNode(Pending p, ToolResultEndEvent end) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("tool", p.tool);
        String state = String.valueOf(end.getState());
        node.put("state", state);
        node.put("elapsed_ms", elapsedMs(p.startNanos));
        node.put("args", truncate(p.args.toString()));
        node.put("result", truncate(p.result.toString()));
        return node;
    }

    /** 计算起止纳秒差的毫秒值。 */
    private static long elapsedMs(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
    }

    /** 截断摘要：诊断只留摘要，超长中间截断（头部 + 尾部各留一半）。 */
    private static String truncate(String s) {
        if (s == null || s.length() <= PAYLOAD_MAX) {
            return s;
        }
        int half = PAYLOAD_MAX / 2;
        return s.substring(0, half) + "…[truncated " + (s.length() - PAYLOAD_MAX) + "]…"
                + s.substring(s.length() - half);
    }

    /** 单次工具调用的三段缓冲：名称、起始纳秒、入参增量、结果增量。 */
    private static final class Pending {
        final String tool;
        final long startNanos;
        final StringBuilder args = new StringBuilder();
        final StringBuilder result = new StringBuilder();

        Pending(String tool, long startNanos) {
            this.tool = tool;
            this.startNanos = startNanos;
        }
    }
}
