package com.ai.config;

import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MCP 工具源装配（tasks 6.1/6.2 + R3 多 server 升级）。
 *
 * <p>把配置的每个 MCP server 构建为独立 {@link McpClientWrapper}，工具名、参数 schema、
 * 描述全部来自运行时各 server 的 tools/list 响应，由模型自行决定调用哪个；
 * 本工程业务代码不维护工具名清单、别名映射或翻译层（spec tool-calling 红线）。
 *
 * <p>关键取舍（对齐 design「商用红线」与 D-R3-1）：
 * <ul>
 *   <li>连接懒初始化：bean 创建时不连服务，首次 {@code registerMcpClient} 才握手；
 *       任一 server 握手（含 tools/list）失败由 {@code HarnessAgentRuntime} 抛异常
 *       → 应用启动失败——fail-fast 锚定连接，不锚定工具名存在性（server 有权单边增删工具）。</li>
 *   <li>地址全部来自配置（clients 列表），代码零硬编码端点（spec「端点变更不应要求改代码」）。</li>
 *   <li>单工具调用预算：超时以工具失败结果回喂模型，由模型决定致歉/换路径，
 *       不中断整轮对话（tasks 6.3）。每个 client 独立超时配置。</li>
 *   <li>多 server 形态（R3）：领域 Agent 按 client id 绑定 server（design §2），
 *       工具集从所绑 server 动态全量注册——工具名不出现在任何配置里。</li>
 * </ul>
 * @author ai-cs-platform
 */
@Configuration
public class McpToolkitConfig {

    /** base-url 裸 host:port（无路径）判定：命中则补默认端点 /mcp，有路径则尊重原值。 */
    private static final java.util.regex.Pattern BARE_HOST_PATTERN =
            java.util.regex.Pattern.compile("https?://[^/]+");

    private static final Logger log = LoggerFactory.getLogger(McpToolkitConfig.class);

    /**
     * 构建 MCP client 注册表 bean：id → wrapper，保持配置顺序（LinkedHashMap）。
     *
     * <p>Map 形态是领域绑定（DomainAgentRegistry 按 id 取 wrapper）与单数消费方
     * （取唯一值即可）的共同事实源。@Bean 生命周期由容器管理，停机时逐个 close
     * 底层连接，不泄漏 HTTP 连接池。
     *
     * @param properties 平台类型化配置（clients 列表来自 ai.cs.mcp.clients）
     * @return 有序的 MCP client 注册表（key = 配置 id）
     */
    @Bean(destroyMethod = "closeAll")
    public McpClientRegistry mcpClientRegistry(AiCsProperties properties) {
        List<AiCsProperties.Mcp.Client> clients = properties.getMcp().effectiveClients();
        Map<String, McpClientWrapper> registry = new LinkedHashMap<>();
        for (AiCsProperties.Mcp.Client client : clients) {
            // base-url 已含 /mcp 路径时 endpoint 留空不重复拼接；只给根地址时补默认端点
            String url = joinUrl(client.getBaseUrl(), client.getEndpoint());
            McpClientWrapper wrapper = McpClientBuilder.create(client.getId())
                    .streamableHttpTransport(url)
                    // 单工具调用预算：MCP 调用超时后以失败结果回喂模型（tasks 6.3）
                    .timeout(java.time.Duration.ofMillis(client.getTimeoutMs()))
                    .buildSync();
            registry.put(client.getId(), wrapper);
            log.info("MCP client 已配置：id={} url={} timeout={}ms", client.getId(), url, client.getTimeoutMs());
        }
        return new McpClientRegistry(registry);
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
        if (BARE_HOST_PATTERN.matcher(root).matches()) {
            String path = (endpoint == null || endpoint.isBlank()) ? "/mcp"
                    : (endpoint.startsWith("/") ? endpoint : "/" + endpoint);
            return root + path;
        }
        return root;
    }
}
