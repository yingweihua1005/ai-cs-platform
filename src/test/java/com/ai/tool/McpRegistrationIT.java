package com.ai.tool;

import com.ai.config.AiCsProperties;
import com.ai.config.McpClientRegistry;
import com.ai.config.McpToolkitConfig;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 MCP 集成验收。显式指定 -Dtest=McpRegistrationIT，使用两个独立密钥的 mcp-test-server。
 * 第一个端点可以在首次连接失败后启动。只读查询测试用户 6，不输出签名、订单或用户信息。
 *
 * @author ai-cs-platform
 */
@ExtendWith(OutputCaptureExtension.class)
class McpRegistrationIT {

    /** AT-MCP-01/03/04：先真实建连，再检查冲突、原始定义和逐客户端签名。 */
    @Test
    void atMcp01And03And04RegisterAndCallRealTools(CapturedOutput output) throws Exception {
        AiCsProperties properties = new AiCsProperties();
        properties.getMcp().setClients(List.of(client("first"), client("second")));
        properties.getMcp().setStartupMaxAttempts(5);
        try (McpClientRegistry registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            McpToolRegistrar registrar = new McpToolRegistrar(registry);
            Toolkit main = new Toolkit();
            IllegalStateException conflict = assertThrows(IllegalStateException.class,
                    () -> registrar.registerAll(main));
            assertTrue(conflict.getMessage().contains("first") && conflict.getMessage().contains("second"));
            assertTrue(main.getToolNames().isEmpty());

            // 用真实工具占用本地名称，冲突不能覆盖它，也不能漏入同批次的其他工具。
            Toolkit source = registry.all().get("first").toolkit();
            AgentTool existing = source.getTool("list_orders");
            assertTrue(IdentityGuardedTool.needsGuard(existing));
            main.registerAgentTool(existing);
            assertThrows(IllegalStateException.class, () -> registrar.register(main, List.of("second")));
            assertEquals(Set.of(existing.getName()), main.getToolNames());
            assertSame(existing, main.getTool(existing.getName()));

            for (String id : registry.all().keySet()) {
                Toolkit domain = new Toolkit();
                registrar.register(domain, List.of(id));
                assertEquals(registry.all().get(id).toolkit().getToolNames(), domain.getToolNames());
                assertFalse(domain.getToolSchemas().stream()
                        .anyMatch(schema -> schema.getParameters().toString().contains("callerToken")));
                assertSignedOrderQuery(domain.getTool(existing.getName()));
            }
            assertTrue(IdentityGuardedTool.needsGuard(existing));
        }
        // 两个端点均已上线，单独验证默认单端点主 Agent 的实际成功路径。
        properties.getMcp().setClients(List.of(client("first")));
        try (McpClientRegistry registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            Toolkit main = new Toolkit();
            new McpToolRegistrar(registry).registerAll(main);
            assertSignedOrderQuery(main.getTool("list_orders"));
        }
        verifyPartialStartupCleanup(output);
    }

    /** AT-MCP-02：前一个端点已成功，后一个持续拒绝连接时，前者也应随本批次释放。 */
    private void verifyPartialStartupCleanup(CapturedOutput output) throws java.io.IOException {
        AiCsProperties properties = new AiCsProperties();
        var ready = client("first");
        ready.setId("ready");
        var unavailable = client("second");
        unavailable.setId("unavailable");
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            unavailable.setBaseUrl("http://127.0.0.1:" + socket.getLocalPort());
        }
        properties.getMcp().setClients(List.of(ready, unavailable));
        properties.getMcp().setStartupMaxAttempts(2);
        properties.getMcp().setStartupBackoffMs(10);
        var error = assertThrows(IllegalStateException.class,
                () -> new McpToolkitConfig().mcpClientRegistry(properties));
        assertTrue(error.getMessage().contains("unavailable"));
        assertEquals(2, output.getAll().lines()
                .filter(line -> line.contains("Closing MCP sync client: unavailable")).count());
        assertTrue(output.getAll().contains("Closing MCP sync client: ready"));
    }

    /** @param tool 经过域装配的工具，真实服务端验签通过并返回订单才能通过断言 */
    private void assertSignedOrderQuery(AgentTool tool) {
        RuntimeContext ctx = RuntimeContext.builder().userId("1:6").sessionId("mcp-it").build();
        ctx.put("turnId", "mcp-it");
        var result = tool.callAsync(ToolCallParam.builder().runtimeContext(ctx)
                .input(Map.of("callerToken", "invalid")).build()).block();
        assertNotNull(result);
        assertTrue(result.getOutput().stream()
                .anyMatch(block -> block instanceof TextBlock text && text.getText().contains("ORD-")),
                "未读到测试订单，请检查服务端验签和测试库");
    }

    /** @param id 独立客户端 ID
     * @return 由外部提供地址与密钥，缺失直接失败
     */
    private AiCsProperties.Mcp.Client client(String id) {
        var client = new AiCsProperties.Mcp.Client();
        client.setId(id);
        String prefix = "AICS_IT_" + id.toUpperCase(java.util.Locale.ROOT);
        client.setBaseUrl(System.getenv(prefix + "_URL"));
        client.setCallerSecret(System.getenv(prefix + "_SECRET"));
        assertNotNull(client.getBaseUrl(), prefix + "_URL");
        assertNotNull(client.getCallerSecret(), prefix + "_SECRET");
        return client;
    }
}
