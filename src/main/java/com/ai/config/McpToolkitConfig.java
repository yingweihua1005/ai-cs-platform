package com.ai.config;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

/**
 * 启动期按客户端隔离 SDK 原生注册。只对建连和发现的暂时性网络故障做有限重试，
 * 所有端点成功才向容器交付注册表。各实例独立持有连接，业务调用不会进入重试。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Configuration
public class McpToolkitConfig {

    /** base-url 裸 host:port（无路径）判定：命中则补默认端点 /mcp，有路径则尊重原值。 */
    private static final java.util.regex.Pattern BARE_HOST_PATTERN =
            java.util.regex.Pattern.compile("https?://[^/]+");

    /**
     * 配置校验通过后才联网。构造失败时 Spring 尚未接管该 Bean，需主动清理前序连接。
     * @param properties 已校验的端点和启动重试配置
     * @return 按 client id 索引的只读注册结果
     * @throws IllegalStateException 任一端点最终不可用
     */
    @Bean(destroyMethod = "close")
    @DependsOn("startupConfigValidator")
    public McpClientRegistry mcpClientRegistry(AiCsProperties properties) {
        AiCsProperties.Mcp mcp = properties.getMcp();
        Map<String, McpClientRegistry.Source> sources = new LinkedHashMap<>();
        try {
            for (AiCsProperties.Mcp.Client client : mcp.effectiveClients()) {
                sources.put(client.getId(), registerWithRetry(client, mcp));
            }
            return new McpClientRegistry(sources);
        } catch (RuntimeException failure) {
            McpClientRegistry.closeSources(sources.values());
            throw failure;
        }
    }

    /**
     * 每个端点独立计算重试次数，首次失败后按配置间隔指数退避。
     * @param client 当前端点，不在日志中打印整个配置
     * @param mcp 共享的启动策略
     * @return 只包含当前客户端工具的 Toolkit
     */
    private McpClientRegistry.Source registerWithRetry(AiCsProperties.Mcp.Client client, AiCsProperties.Mcp mcp) {
        String url = joinUrl(client.getBaseUrl(), client.getEndpoint());
        RetryConfig policy = RetryConfig.custom()
                .maxAttempts(mcp.getStartupMaxAttempts())
                .intervalFunction(IntervalFunction.ofExponentialBackoff(mcp.getStartupBackoffMs(), 2.0))
                .retryOnException(McpToolkitConfig::isNetworkFailure)
                .build();
        Retry retry = Retry.of(client.getId(), policy);
        retry.getEventPublisher().onRetry(event -> log.warn(
                "MCP 启动连接失败：client={} 重试序号={} 等待={}ms 异常类型={}",
                client.getId(), event.getNumberOfRetryAttempts(), event.getWaitInterval().toMillis(),
                event.getLastThrowable().getClass().getSimpleName()));
        try {
            return retry.executeSupplier(() -> registerOnce(client, url));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("MCP 工具注册失败（client=" + client.getId()
                    + " endpoint=" + url + "），拒绝无工具启动", failure);
        }
    }

    /**
     * 每次尝试都新建客户端与独立工具集。SDK 2.0.4 的 MCP 注册流程会关闭注册失败的客户端，
     * 因此不能在重试时复用上一次的连接或已写入部分工具的 Toolkit。
     * @param client 端点配置
     * @param url 已拼接的 MCP 地址
     * @return SDK 完成握手和工具发现后的工具集
     */
    private McpClientRegistry.Source registerOnce(AiCsProperties.Mcp.Client client, String url) {
        Duration timeout = Duration.ofMillis(client.getTimeoutMs());
        Toolkit toolkit = new Toolkit();
        McpClientWrapper wrapper = McpClientBuilder.create(client.getId())
                .streamableHttpTransport(url).timeout(timeout).initializationTimeout(timeout).buildSync();
        // 前缀只作用于模型名称，SDK 另存远端原名，tools/call 无需拆串或维护映射。
        String prefix = client.toolPrefix();
        var validated = new ValidatingMcpClient(wrapper, prefix);
        toolkit.registration()
                .mcpClient(validated)
                .mcpToolNamePrefix(prefix)
                .apply();
        return new McpClientRegistry.Source(client, toolkit, validated.definitions());
    }

    /**
     * 沿 SDK 与 Reactor 的包装异常识别连接拒绝、断连、域名解析失败和超时。
     * @param failure 启动异常
     * @return 仅暂时性网络故障允许重试，配置、协议和工具定义错误直接失败
     */
    private static boolean isNetworkFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketException || cause instanceof UnknownHostException
                    || cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException
                    || cause instanceof TimeoutException) {
                return true;
            }
        }
        return false;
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
