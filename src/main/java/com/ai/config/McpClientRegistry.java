package com.ai.config;

import io.agentscope.core.tool.Toolkit;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 每个实例持有一份只读 MCP 注册表。每个客户端独占一个 SDK Toolkit，负责连接的生命周期。
 * 主 Agent 和领域 Agent 仅复用其中的工具，不重复握手，不在这里保存任何用户或轮次状态。
 *
 * @author ai-cs-platform
 */
public class McpClientRegistry implements AutoCloseable {

    /** 一次成功注册的配置与工具必须成对使用，防止工具和签名密钥来自不同客户端。 */
    public record Source(AiCsProperties.Mcp.Client client, Toolkit toolkit,
                         Map<String, io.modelcontextprotocol.spec.McpSchema.Tool> definitions) {
    }

    private final Map<String, Source> sources;

    /**
     * 构造后不再修改，保留配置顺序以便定位冲突。
     * @param sources 客户端 ID 与其注册结果
     */
    public McpClientRegistry(Map<String, Source> sources) {
        this.sources = Collections.unmodifiableMap(new LinkedHashMap<>(sources));
    }

    /** @return 全部来源，只读视图供各 Agent 在启动时选择 */
    public Map<String, Source> all() {
        return sources;
    }

    /** Spring 停机或启动中止时释放成功注册的连接。SDK 逐个关闭，单个失败只记录告警。 */
    @Override
    public void close() {
        closeSources(sources.values());
    }

    /** @param registered 当前已完成注册的来源，构建中途失败时也必须释放 */
    static void closeSources(java.util.Collection<Source> registered) {
        registered.forEach(source -> source.toolkit().closeMcpClients());
    }
}
