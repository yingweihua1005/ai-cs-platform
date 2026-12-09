package com.ai.tool;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP 工具的跨进程链路追踪包装（tasks 6.5 可观测）：把当前轮次 turnId 作为
 * <b>可选参数 traceId</b> 注入所有 MCP 工具入参（叠加在身份包装之外层）。
 *
 * <p>价值：MCP server（8081）是独立进程，调用方只能看到总耗时；server 端读到
 * traceId 后写 MDC、按段计时、并在文本返回头部附加 {@code [mcp-timing]} 行——
 * 两个进程的耗时分解可按 turnId 关联同屏排障。
 *
 * <p>降级语义：turnId 缺失（离线评测、诊断关闭等场景）时原样透传，不打扰调用。
 * traceId 在 server 端 schema 里是可选参数，不传时返回内容与历史版本一致。
 * @author ai-cs-platform
 */
public final class TracedTool implements AgentTool {

    private final AgentTool delegate;

    /**
     * @param delegate 被包装的原始（或已含身份包装的）工具
     */
    public TracedTool(AgentTool delegate) {
        this.delegate = delegate;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public String getDescription() {
        return delegate.getDescription();
    }

    @Override
    public Map<String, Object> getParameters() {
        return delegate.getParameters();
    }

    @Override
    public Map<String, Object> getOutputSchema() {
        return delegate.getOutputSchema();
    }

    @Override
    public boolean isReadOnly() {
        return delegate.isReadOnly();
    }

    @Override
    public Boolean getStrict() {
        return delegate.getStrict();
    }

    /**
     * 执行工具调用：RuntimeContext 有 turnId 就注入 traceId，缺失则原样透传。
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        RuntimeContext ctx = param.getRuntimeContext();
        Object turnId = ctx == null ? null : ctx.get("turnId");
        if (turnId == null || String.valueOf(turnId).isBlank()
                || "null".equals(String.valueOf(turnId))) {
            // 无轮次上下文（离线评测/独立工具调试）：不注入，调用语义不变
            return delegate.callAsync(param);
        }
        Map<String, Object> merged = new LinkedHashMap<>(
                param.getInput() == null ? Map.of() : param.getInput());
        // 覆盖注入：模型看到的 traceId 只是提示，真实轮次归属以平台注入为准
        merged.put("traceId", String.valueOf(turnId));
        return delegate.callAsync(ToolCallParam.builder(param).input(merged).build());
    }
}
