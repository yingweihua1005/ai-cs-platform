package com.ai.config;

import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * MCP 工具源装配（tasks 6.1/6.2）：把 MCP server 的 tools/list 直接注册给 AgentScope Toolkit。
 *
 * <p>工具名、参数 schema、描述全部来自运行时 MCP 响应，由模型自行决定调用哪个；
 * 本工程业务代码不维护工具名清单、别名映射或翻译层（spec tool-calling 红线）。
 *
 * <p>关键取舍（对齐 design「商用红线」）：
 * <ul>
 *   <li>连接懒初始化：bean 创建时不连服务，首次 {@code registerMcpClient} 才握手；
 *       握手（含 tools/list）失败由 {@code HarnessAgentRuntime} 抛异常 → 应用启动失败，
 *       不做「无工具静默启动」——无工具的 Agent 会编造业务数据（tasks 6.2）。</li>
 *   <li>地址全部来自配置，代码零硬编码端点（spec「端点变更不应要求改代码」）。</li>
 *   <li>单工具调用预算：超时以工具失败结果回喂模型，由模型决定致歉/换路径，
 *       不中断整轮对话（tasks 6.3）。</li>
 * </ul>
 */
@Configuration
public class McpToolkitConfig {

    private static final Logger log = LoggerFactory.getLogger(McpToolkitConfig.class);

    /**
     * 构建 MCP 客户端包装 bean（Streamable HTTP 传输）。
     *
     * <p>{@code destroyMethod="close"}：应用停机时关闭底层连接，不泄漏 HTTP 连接池。
     *
     * @param properties 平台类型化配置（地址/端点/超时均来自配置，可审计）
     * @return 懒连接的 MCP 客户端包装
     */
    @Bean(destroyMethod = "close")
    public McpClientWrapper mcpClientWrapper(AiCsProperties properties) {
        AiCsProperties.Mcp mcp = properties.getMcp();
        String url = joinUrl(mcp.getBaseUrl(), mcp.getEndpoint());
        McpClientWrapper wrapper = McpClientBuilder.create("ai-cs-mcp")
                .streamableHttpTransport(url)
                // 单工具调用预算：MCP 调用超时后以失败结果回喂模型（tasks 6.3）
                .timeout(Duration.ofMillis(mcp.getTimeoutMs()))
                .buildSync();
        log.info("MCP 工具源已配置 -> {} (timeout={}ms)", url, mcp.getTimeoutMs());
        return wrapper;
    }

    /**
     * 拼接 base-url 与 endpoint：base-url 已含 /mcp 路径时 endpoint 留空不重复拼接；
     * 只给根地址时用 endpoint（默认 /mcp）补全。斜杠归一化防止 `//mcp` 这类脏路径。
     *
     * @param baseUrl  配置的 MCP 地址（必填，StartupConfigValidator 已校验）
     * @param endpoint 可选端点路径（空则默认 /mcp，仅当 base-url 无路径时追加）
     * @return 完整 MCP 端点 URL
     */
    private static String joinUrl(String baseUrl, String endpoint) {
        String root = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        // base-url 无任何路径（裸 host:port）时补默认端点；有路径（如已含 /mcp）则尊重原值
        if (root.matches("https?://[^/]+")) {
            String path = (endpoint == null || endpoint.isBlank()) ? "/mcp"
                    : (endpoint.startsWith("/") ? endpoint : "/" + endpoint);
            return root + path;
        }
        return root;
    }
}
