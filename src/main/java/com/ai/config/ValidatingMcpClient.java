package com.ai.config;

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import reactor.core.publisher.Mono;

/**
 * 校验 SDK 即将注册的真实 tools/list 响应。SDK 将同名工具放入 Map 后无法再识别重复项，
 * 所以在写入前检查同一响应，不另发请求。同时保留发现定义，握手、调用和资源释放均由原客户端负责。
 *
 * @author ai-cs-platform
 */
final class ValidatingMcpClient extends McpClientWrapper {

    /** OpenAI 兼容的函数名限制适用于完整名称，截断或替换可能合并不同工具。 */
    private static final Pattern FUNCTION_NAME = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private final McpClientWrapper delegate;
    private final String prefix;
    /** 仅用于启动期交接，包含 SDK AgentTool 未保留的注解和元数据。 */
    private volatile Map<String, McpSchema.Tool> definitions = Map.of();

    /** @return 与 SDK 同次发现的不可变定义，键为最终注册名。 */
    Map<String, McpSchema.Tool> definitions() {
        return definitions;
    }

    /**
     * @param delegate 本次尝试新建的 SDK 客户端
     * @param prefix 传给 SDK 的同一个模型工具名前缀
     */
    ValidatingMcpClient(McpClientWrapper delegate, String prefix) {
        super(delegate.getName());
        this.delegate = delegate;
        this.prefix = prefix;
    }

    /** @return 通过校验的原始工具列表，校验异常由 SDK 注册流程关闭连接 */
    @Override
    public Mono<List<McpSchema.Tool>> listTools() {
        return delegate.listTools().doOnNext(tools -> {
            validateNames(prefix, tools);
            definitions = tools.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                    tool -> prefix + tool.name(), tool -> tool));
        });
    }

    /**
     * 只检查本次返回的工具，名称按大小写精确匹配，不保留跨请求状态。
     * @param prefix 客户端命名空间
     * @param tools 待注册的原始定义
     * @throws IllegalStateException 名称为空、不受模型支持或同源重复
     */
    static void validateNames(String prefix, List<McpSchema.Tool> tools) {
        Set<String> names = new HashSet<>();
        for (McpSchema.Tool tool : tools) {
            String raw = tool.name();
            if (raw == null || raw.isBlank() || !FUNCTION_NAME.matcher(prefix + raw).matches()) {
                // 远端名称可能含控制字符，不将未经验证的内容拼进日志。
                throw new IllegalStateException("MCP 工具名称非法，前缀=" + prefix
                        + "，工具序号=" + (names.size() + 1) + "，完整名称须符合 " + FUNCTION_NAME);
            }
            if (!names.add(raw)) {
                throw new IllegalStateException("同一 MCP 客户端返回重复工具：" + prefix + raw);
            }
        }
    }

    /** @return 原客户端的握手结果，不重复初始化 */
    @Override
    public Mono<Void> initialize() {
        return delegate.initialize();
    }

    /** @return 真实连接状态 */
    @Override
    public boolean isInitialized() {
        return delegate.isInitialized();
    }

    /** @return 原客户端缓存的远端定义 */
    @Override
    public McpSchema.Tool getCachedTool(String toolName) {
        return delegate.getCachedTool(toolName);
    }

    /** @return 连接当前是否允许传递元数据 */
    @Override
    public boolean isPropagateMeta() {
        return delegate.isPropagateMeta();
    }

    /** @param enabled 连接级元数据开关，与 SDK 客户端保持一致 */
    @Override
    public void setPropagateMeta(boolean enabled) {
        delegate.setPropagateMeta(enabled);
    }

    /** 直接透传 SDK 保存的远端原名和入参，不重试业务请求。 */
    @Override
    public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
        return delegate.callTool(toolName, arguments);
    }

    /** 带元数据的调用保留 SDK 注入的调用标识和传播策略。 */
    @Override
    public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments,
                                                  Map<String, Object> meta) {
        return delegate.callTool(toolName, arguments, meta);
    }

    /** 注册失败或容器停机时释放原始连接。 */
    @Override
    public void close() {
        delegate.close();
    }
}
