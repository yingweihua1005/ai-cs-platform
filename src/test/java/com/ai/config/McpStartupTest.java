package com.ai.config;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AT-MCP-02：用本机已关闭端口触发真实连接拒绝，校验重试上限与配置校验。
 * @author ai-cs-platform
 */
@ExtendWith(OutputCaptureExtension.class)
class McpStartupTest {

    /** 持续离线时实际建连两次，只等待一次，异常指向端点且输出不含密钥。 */
    @Test
    void atMcp02StopsAfterTwoAttempts(CapturedOutput output) throws IOException {
        AiCsProperties properties = new AiCsProperties();
        AiCsProperties.Mcp mcp = properties.getMcp();
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            mcp.setBaseUrl("http://127.0.0.1:" + socket.getLocalPort());
        }
        mcp.setCallerSecret(UUID.randomUUID().toString());
        mcp.setTimeoutMs(2000);
        mcp.setStartupMaxAttempts(2);
        mcp.setStartupBackoffMs(10);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> new McpToolkitConfig().mcpClientRegistry(properties));
        assertTrue(failure.getMessage().contains(mcp.getBaseUrl()));
        assertEquals(1, output.getAll().lines().filter(line -> line.contains("MCP 启动连接失败")).count());
        assertFalse(output.getAll().contains(mcp.getCallerSecret()));
        assertFalse(mcp.toString().contains(mcp.getCallerSecret()));
    }

    /** 非法退避参数及超时必须在配置阶段一次报全，不进入 MCP 网络初始化。 */
    @Test
    void atMcp02RejectsInvalidBudgets() {
        AiCsProperties properties = new AiCsProperties();
        properties.getMcp().setStartupMaxAttempts(7);
        properties.getMcp().setStartupBackoffMs(0);
        properties.getMcp().setTimeoutMs(0);
        StartupConfigValidator validator = new StartupConfigValidator(properties,
                new StandardEnvironment(), null, null, null);
        String error = assertThrows(IllegalStateException.class, validator::afterPropertiesSet).getMessage();
        assertTrue(error.contains("startup-max-attempts"));
        assertTrue(error.contains("startup-backoff-ms"));
        assertTrue(error.contains("mcp.clients[0].timeout-ms"));
    }
}
