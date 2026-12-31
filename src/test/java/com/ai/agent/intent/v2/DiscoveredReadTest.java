package com.ai.agent.intent.v2;

import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** AT-READ-03 校验边界值，只测纯回执解析，不替代真实 MCP 集成测试。 */
class DiscoveredReadTest {
    /** AT-READ-02 只测试 SDK 注解判断。缺少只读标志、标为写或存在相反的破坏性声明都不得发布。 */
    @Test
    void ambiguousOrDestructiveHintsNeverAuthorize() {
        assertFalse(DiscoveredRead.readOnly(McpSchema.Tool.builder().name("unknown").build()));
        for (var hints : List.of(new McpSchema.ToolAnnotations(null, false, false, true, false, false),
                new McpSchema.ToolAnnotations(null, true, true, true, false, false))) {
            var definition = new McpSchema.Tool("operation", null, null, null, null, hints, null);
            assertFalse(DiscoveredRead.readOnly(definition));
        }
    }

    /** 零和大于单页的总数均有效。截断列表、负数、字符串与小数不能作为精确统计。 */
    @Test
    void totalMustBeNonNegativeInteger() throws Exception {
        var count = new DiscoveredRead("GENERAL", RouteDecision.Action.COUNT, Map.of(), null);
        for (String valid : List.of("{\"total\":0}", "{\"total\":10001}")) {
            assertEquals(valid, count.project(valid));
        }
        for (String invalid : List.of("[]", "{}", "{\"total\":-1}", "{\"total\":0.5}", "{\"total\":\"3\"}",
                "{\"total\":9223372036854775808}", "{\"total\":0,\"error\":true}")) {
            assertThrows(RouteDecision.RejectedException.class, () -> count.project(invalid));
        }
    }

    /** 空数组有效，缺少编号或状态时拒绝整份列表。 */
    @Test
    void listProjectsOnlyDeclaredFields() throws Exception {
        var contract = new DomainCatalog.Read("example", "key", "ref", "state");
        var list = new DiscoveredRead("GENERAL", RouteDecision.Action.LIST, Map.of(), contract);
        assertEquals("[]", list.project("[]"));
        assertEquals("[{\"ref\":\"A\",\"state\":\"OK\"}]",
                list.project("[{\"ref\":\"A\",\"state\":\"OK\",\"extra\":1}]"));
        for (String invalid : List.of("{}", "[{}]", "[{\"ref\":\"A\"}]", "[{\"ref\":\"A\",\"state\":null}]")) {
            assertThrows(RouteDecision.RejectedException.class, () -> list.project(invalid));
        }
    }
}
