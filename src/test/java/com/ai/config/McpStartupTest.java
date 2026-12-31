package com.ai.config;

import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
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

    /** AT-MCP-07：直接检查 SDK 返回类型的名称边界，不建立网络连接。 */
    @Test
    void atMcp07ValidatesBeforeSdkCanOverwriteNames() {
        String prefix = "main-mcp__";
        String longest = "a".repeat(64 - prefix.length());
        var valid = McpSchema.Tool.builder().name(longest).build();
        assertDoesNotThrow(() -> ValidatingMcpClient.validateNames(prefix, List.of(valid)));
        assertThrows(IllegalStateException.class,
                () -> ValidatingMcpClient.validateNames(prefix, List.of(valid, valid)));
        for (String raw : List.of(longest + "a", "bad.name", " ")) {
            // 直接用反序列化入口的 record，避免 Builder 提前拒绝空白名称。
            var invalid = new McpSchema.Tool(raw, null, null, null, null, null, null);
            assertThrows(IllegalStateException.class,
                    () -> ValidatingMcpClient.validateNames(prefix, List.of(invalid)));
        }
    }

    /** AT-MCP-07：在启动校验中拒绝非法或重复的客户端 ID。 */
    @Test
    void atMcp07RejectsInvalidClientIds() {
        var first = new AiCsProperties.Mcp.Client();
        var second = new AiCsProperties.Mcp.Client();
        first.setId("bad.id");
        second.setId(first.getId());
        var properties = new AiCsProperties();
        properties.getMcp().setClients(List.of(first, second));
        var validator = new StartupConfigValidator(properties, new StandardEnvironment(),
                null, null, null, null);
        String error = assertThrows(IllegalStateException.class, validator::afterPropertiesSet).getMessage();
        assertTrue(error.contains("clients[0].id"));
        assertTrue(error.contains("重复 id"));
    }

    /** AT-IR-24：配置校验阶段即拒绝空来源和未配置的来源，不能自动使用其他客户端。 */
    @Test
    void rejectsMissingTrustedClientBeforeDiscovery() {
        for (String source : List.of("", "unregistered")) {
            var properties = new AiCsProperties();
            var domain = new AiCsProperties.Agent.Domain();
            domain.setEnabled(true);
            domain.setClient(source);
            properties.getAgent().getDomains().put("test", domain);
            var validator = new StartupConfigValidator(properties, new StandardEnvironment(),
                    null, null, null, null);
            var error = assertThrows(IllegalStateException.class, validator::afterPropertiesSet);
            assertTrue(error.getMessage().contains("ai.cs.agent.domains.client"));
        }
    }

    /** AT-MA-03：分支超时与单批容量不能关闭。 */
    @Test
    void rejectsUnboundedDomainExecution() {
        var properties = new AiCsProperties();
        properties.getAgent().getRouting().setBranchTimeoutSeconds(0);
        properties.getAgent().getRouting().setMaxSubtasks(0);
        var validator = new StartupConfigValidator(properties, new StandardEnvironment(),
                null, null, null, null);
        var error = assertThrows(IllegalStateException.class, validator::afterPropertiesSet);
        assertTrue(error.getMessage().contains("branch-timeout-seconds"));
        assertTrue(error.getMessage().contains("max-subtasks"));
    }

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
                new StandardEnvironment(), null, null, null, null);
        String error = assertThrows(IllegalStateException.class, validator::afterPropertiesSet).getMessage();
        assertTrue(error.contains("startup-max-attempts"));
        assertTrue(error.contains("startup-backoff-ms"));
        assertTrue(error.contains("mcp.clients[0].timeout-ms"));
    }
}
