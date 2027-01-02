package com.ai.tool;

import com.ai.agent.intent.v2.DomainScope;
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

    private static final String TRACE_FIELD = "traceId";
    private static final String PROPERTIES = "properties";
    private final AgentTool delegate;
    private final boolean evaluation;

    /**
     * @param delegate 被包装的原始（或已含身份包装的）工具
     */
    public TracedTool(AgentTool delegate) {
        this(delegate, false);
    }

    /** 专用部署即使上下文丢失也须拒绝未授权的工具调用。 */
    public TracedTool(AgentTool delegate, boolean evaluation) {
        this.delegate = delegate;
        this.evaluation = evaluation;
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
        com.ai.diagnostic.TurnTrace.from(ctx).authorize(evaluation);
        // V2 在身份及 trace 注入之前复核模型实参，防止对同一授权换号或二次派发。
        com.ai.agent.intent.v2.RouteRun route = com.ai.agent.intent.v2.RouteRun.current(ctx);
        DomainScope scope = route == null ? null : DomainScope.require(ctx);
        if (scope != null) {
            scope.beforeRemote(getName(), param);
        }
        Object turnId = ctx == null ? null : ctx.get("turnId");
        if (turnId == null || String.valueOf(turnId).isBlank()
                || "null".equals(String.valueOf(turnId))) {
            // 无轮次上下文（离线评测/独立工具调试）：不注入，调用语义不变
            return delegate.callAsync(param);
        }
        Map<String, Object> merged = new LinkedHashMap<>(
                param.getInput() == null ? Map.of() : param.getInput());
        // 覆盖注入：模型看到的 traceId 只是提示，真实轮次归属以平台注入为准
        // 不向未声明跟踪字段的外部只读工具追加额外参数。
        boolean acceptsTrace = delegate.getParameters().get(PROPERTIES) instanceof Map<?, ?> fields
                && fields.containsKey(TRACE_FIELD);
        if (merged.containsKey(TRACE_FIELD) || acceptsTrace) {
            merged.put(TRACE_FIELD, String.valueOf(turnId));
        }
        var remote = com.ai.diagnostic.TurnTrace.from(ctx).child("MCP", getName());
        if (param.getToolUseBlock() != null) {
            remote.linkCall(param.getToolUseBlock().getId());
        }
        var observation = remote.versionCall("MCP", "tool." + getName()).start();
        try {
            Mono<ToolResultBlock> response = delegate.callAsync(ToolCallParam.builder(param).input(merged).build());
            Mono<ToolResultBlock> verified = scope == null ? response
                    : response.map(result -> scope.verifyReceipt(param, result, remote));
            return verified.doOnSuccess(result -> {
                String state = result == null ? "EMPTY" : String.valueOf(result.getState());
                boolean error = "ERROR".equals(state) || result == null;
                if (scope != null) {
                    remote.attr("verified", !error);
                }
                observation.finish(error ? "FAILED" : "RETURNED", Map.of("tool.server", "UNKNOWN"));
                remote.attr("state", state).finish(error ? "FAILED" : "OK",
                        error ? "未取得可核验的工具结果" : "工具已返回");
            }).doOnError(error -> observation.finish("FAILED"))
                    .doOnCancel(() -> observation.finish("CANCELLED"))
                    .doOnError(error -> remote.finish("FAILED", "工具请求失败"))
                    .doOnCancel(() -> remote.finish("INTERRUPTED", "调用取消"));
        } catch (RuntimeException failure) {
            observation.finish("FAILED");
            remote.finish("FAILED", "工具未完成");
            throw failure;
        }
    }
}
