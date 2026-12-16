package com.ai.tool;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 工具的身份注入包装（tasks 6.4 安全红线：用户只能查自己的数据）。
 *
 * <p>机制：在「模型 → MCP」的调用边界做三件事——
 * <ol>
 *   <li>从 RuntimeContext 取服务端已认证的 userId（模型不可见，不可伪造）；</li>
 *   <li>fail closed：身份缺失即拒绝调用，绝不放行到 MCP；</li>
 *   <li>以共享密钥签名生成 callerToken 注入工具入参，<b>覆盖</b>模型可能提供的任何值
 *       （该字段已从模型可见定义移除，执行时仍然覆盖输入）。</li>
 * </ol>
 * MCP server 端校验签名并把归属过滤放进 SQL，形成双端防御。
 *
 * <p>判定依据是 <b>schema 而非工具名</b>：凡 {@code inputSchema.properties} 含
 * {@code callerToken} 字段的工具即身份保护工具——工具清单来自 tools/list（唯一事实源），
 * 代码不维护工具名清单（spec tool-calling 红线）；server 端新增/改名身份保护工具无需改本类。
 *
 * <p>实现说明：AgentScope 2.0.4 无 ToolCallInterceptor，这里通过实现 AgentTool 接口
 * 包装原 McpTool 再装入目标 Toolkit：参数在离开模型、进入真实执行前
 * 被确定性改写。
 * @author ai-cs-platform
 */
public final class IdentityGuardedTool implements AgentTool {

    /** 身份保护工具的 schema 标记字段：server 端约定用该可选字段承接服务端注入的身份令牌。 */
    public static final String CALLER_TOKEN_FIELD = "callerToken";
    private static final String PROPERTIES = "properties";
    private static final String REQUIRED = "required";

    private final AgentTool delegate;
    private final String secret;

    /**
     * @param delegate 被包装的原始 MCP 工具
     * @param secret   调用方身份令牌签名密钥（与 MCP server 共享）
     */
    public IdentityGuardedTool(AgentTool delegate, String secret) {
        this.delegate = delegate;
        this.secret = secret;
    }

    /**
     * 判断工具是否需要身份注入：schema 的 properties 含 callerToken 字段即需要。
     *
     * <p>这是「无工具名清单」约束的实现核心——身份保护的范围由 server 端 tools/list
     * 返回的 schema 自描述，平台侧零硬编码。
     *
     * @param tool 待判定的工具
     * @return true 表示该工具的调用需要平台注入身份令牌
     */
    public static boolean needsGuard(AgentTool tool) {
        Map<String, Object> params = tool.getParameters();
        if (params == null) {
            return false;
        }
        Object props = params.get(PROPERTIES);
        return props instanceof Map<?, ?> m && m.containsKey(CALLER_TOKEN_FIELD);
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public String getDescription() {
        return delegate.getDescription();
    }

    /**
     * 返回模型使用的参数副本。原工具会被多个 Agent 复用，不能原地删除身份标记。
     * @return 保留业务字段、约束及嵌套定义，仅隐藏平台负责的顶层身份参数
     */
    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> schema = new LinkedHashMap<>(delegate.getParameters());
        if (schema.get(PROPERTIES) instanceof Map<?, ?> properties) {
            Map<?, ?> visible = new LinkedHashMap<>(properties);
            visible.remove(CALLER_TOKEN_FIELD);
            schema.put(PROPERTIES, visible);
        }
        // 只删 properties 会留下无法满足的 required 约束。
        if (schema.get(REQUIRED) instanceof List<?> required) {
            schema.put(REQUIRED, required.stream().filter(key -> !CALLER_TOKEN_FIELD.equals(key)).toList());
        }
        return schema;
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
     * 执行工具调用：取认证身份 → 缺失即 fail-closed 拒绝 → 注入签名令牌后委托原工具。
     *
     * <p>覆盖而非追加：模型提供的任何 callerToken 一律无效（安全红线）。
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        RuntimeContext ctx = param.getRuntimeContext();
        String userId = businessUserId(ctx);
        if (userId == null || userId.isBlank()) {
            // fail closed：没有已认证身份就绝不外发业务数据查询
            return Mono.just(ToolResultBlock
                    .text("OwnershipGuard: 当前会话缺少已登录用户身份，无法执行该查询；"
                            + "请引导用户登录后重试，不要编造业务数据。")
                    .withState(ToolResultState.DENIED));
        }
        Map<String, Object> merged = new LinkedHashMap<>(
                param.getInput() == null ? Map.of() : param.getInput());
        // 覆盖而非追加：模型提供的任何 callerToken 一律无效
        merged.put(CALLER_TOKEN_FIELD, CallerTokenSigner.sign(userId, secret));
        return delegate.callAsync(ToolCallParam.builder(param).input(merged).build());
    }

    /**
     * 取「业务用户 ID」用于签名。
     *
     * <p>本平台 RuntimeContext.userId 固化为 {@code tenant:userId}（供 AgentStateStore
     * 做键隔离），但 MCP 侧身份契约是<strong>纯数字</strong>（server 端 Long.parseLong）。
     * 直接拿复合值签名会让 server 解析失败、一律判为身份校验不通过——表现为
     * 「所有订单都查不到」而非越权，属于静默失效。故优先取上下文中单独存放的纯净
     * userId（streamPrimary 在同一 RuntimeContext 里 put），取不到再从复合值剥离租户前缀。
     *
     * @param ctx 当前工具执行的运行时上下文
     * @return 纯数字用户 ID；无法取得时返回 null（调用方 fail-closed）
     */
    private static String businessUserId(RuntimeContext ctx) {
        if (ctx == null) {
            return null;
        }
        Object pure = ctx.get("userId");
        if (pure != null && !String.valueOf(pure).isBlank()) {
            return String.valueOf(pure);
        }
        String raw = ctx.getUserId();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        // tenant:userId → userId（租户名不含 ':'，故取最后一段即可）
        int sep = raw.lastIndexOf(':');
        return sep >= 0 && sep < raw.length() - 1 ? raw.substring(sep + 1) : raw;
    }
}
