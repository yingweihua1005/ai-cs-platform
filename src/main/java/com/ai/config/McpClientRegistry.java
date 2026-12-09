package com.ai.config;

import io.agentscope.core.tool.mcp.McpClientWrapper;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Getter;

/**
 * MCP client 注册表（R3 多 server 形态）：配置 id → 客户端包装的有序映射。
 *
 * <p>它是领域绑定（DomainAgentRegistry 按 {@code ai.cs.agent.domains[].mcp-clients}
 * 取 wrapper 注册工具）与主 Agent 全量注册的共同事实源；替换 R1 时代的单个
 * {@code mcpClientWrapper} bean——消费方不再「只有唯一 server」。
 *
 * <p>closeAll 由 {@code @Bean(destroyMethod)} 驱动：应用停机时逐个关闭底层连接，
 * 不泄漏 HTTP 连接池（与 R1 单 client 行为一致）。
 * @author ai-cs-platform
 */
public class McpClientRegistry implements AutoCloseable {

    /** id → wrapper 有序映射（构建后只读，多实例下每实例一份连接池）。 */
    @Getter
    private final Map<String, McpClientWrapper> clients;

    /**
     * 构建注册表。
     *
     * @param clients 有序映射（保持 ai.cs.mcp.clients 配置顺序，日志与诊断稳定）
     */
    public McpClientRegistry(Map<String, McpClientWrapper> clients) {
        this.clients = Collections.unmodifiableMap(new LinkedHashMap<>(clients));
    }

    /**
     * 按 id 取 client；不存在时返回 null（调用方 StartupConfigValidator 已保证 id 合法，
     * 运行期查不到属编程错误，此处不抛异常而是让上层显式失败，保留完整上下文）。
     *
     * @param id 配置的 client id
     * @return 对应 wrapper；不存在返回 null
     */
    public McpClientWrapper get(String id) {
        return clients.get(id);
    }

    /**
     * 取全部 client 的只读视图（主 Agent 全量注册用）。
     *
     * @return 不可变映射
     */
    public Map<String, McpClientWrapper> all() {
        return clients;
    }

    /**
     * 关闭全部底层连接（closeAll 由 @Bean(destroyMethod) 驱动；close 是 AutoCloseable
     * 契约方法，try-with-resources 场景同样生效）。
     */
    public void closeAll() {
        clients.values().forEach(wrapper -> {
            try {
                wrapper.close();
            } catch (Exception e) {
                // 停机路径只记短路告警：一个连接关闭失败不应中断其余连接的清理
                org.slf4j.LoggerFactory.getLogger(McpClientRegistry.class)
                        .warn("关闭 MCP client 连接异常：{}", e.getClass().getSimpleName());
            }
        });
    }

    /** AutoCloseable 契约：委托 {@link #closeAll()}。 */
    @Override
    public void close() {
        closeAll();
    }
}
