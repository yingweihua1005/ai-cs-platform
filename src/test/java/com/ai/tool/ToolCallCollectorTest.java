package com.ai.tool;

import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ToolCallCollector 单测：三段事件（START/DELTA/RESULT_END）归集成诊断节点。
 */
class ToolCallCollectorTest {

    /** AT-MCP-05：诊断中完整保留模型调用名，不能丢失来源。 */
    @Test
    void shouldCollectCompleteToolCallLifecycle() {
        ToolCallCollector c = new ToolCallCollector();
        // 模拟一次完整工具调用的事件序列
        c.onEvent(new ToolCallStartEvent("r1", "call-1", "main-mcp__get_order"));
        c.onEvent(new ToolCallDeltaEvent("r1", "call-1", "main-mcp__get_order", "{\"orderId\":\"ORD-1\"}"));
        c.onEvent(new ToolResultTextDeltaEvent("r1", "call-1", "main-mcp__get_order", "{\"status\":\"SHIPPED\"}"));
        c.onEvent(new ToolResultEndEvent("r1", "call-1", "main-mcp__get_order", ToolResultState.SUCCESS));

        List<Map<String, Object>> nodes = c.flush();
        assertEquals(1, nodes.size());
        Map<String, Object> node = nodes.get(0);
        assertEquals("main-mcp__get_order", node.get("tool"));
        assertEquals("SUCCESS", node.get("state"));
        assertTrue(((String) node.get("args")).contains("ORD-1"));
        assertTrue(((String) node.get("result")).contains("SHIPPED"));
    }

    @Test
    void interruptedCallShouldBeMarkedNotDropped() {
        // 只有 START + DELTA、没有 RESULT_END（超时/异常中断）：flush 时标 INTERRUPTED 不丢弃
        ToolCallCollector c = new ToolCallCollector();
        c.onEvent(new ToolCallStartEvent("r1", "call-1", "get_order"));
        c.onEvent(new ToolCallDeltaEvent("r1", "call-1", "get_order", "{\"a\":1}"));

        List<Map<String, Object>> nodes = c.flush();
        assertEquals(1, nodes.size());
        assertEquals("INTERRUPTED", nodes.get(0).get("state"));
        assertEquals("get_order", nodes.get(0).get("tool"));
    }

    @Test
    void multipleCallsAndEmptyFlush() {
        // 单轮多次调用：各自独立节点；无调用的轮次 flush 为空列表
        ToolCallCollector c = new ToolCallCollector();
        c.onEvent(new ToolCallStartEvent("r1", "c1", "list_orders"));
        c.onEvent(new ToolResultEndEvent("r1", "c1", "list_orders", ToolResultState.SUCCESS));
        c.onEvent(new ToolCallStartEvent("r1", "c2", "get_weather_forecast"));
        c.onEvent(new ToolResultEndEvent("r1", "c2", "get_weather_forecast", ToolResultState.ERROR));

        List<Map<String, Object>> nodes = c.flush();
        assertEquals(2, nodes.size());
        assertEquals("ERROR", nodes.get(1).get("state"));

        assertEquals(0, new ToolCallCollector().flush().size());
    }

    @Test
    void longPayloadShouldBeTruncated() {
        // 超长入参/返回截断为摘要：诊断不落全量（PAYLOAD_MAX=512）
        ToolCallCollector c = new ToolCallCollector();
        c.onEvent(new ToolCallStartEvent("r1", "c1", "t"));
        String big = "x".repeat(2000);
        c.onEvent(new ToolCallDeltaEvent("r1", "c1", "t", big));
        c.onEvent(new ToolResultEndEvent("r1", "c1", "t", ToolResultState.SUCCESS));

        Map<String, Object> node = c.flush().get(0);
        String args = (String) node.get("args");
        assertTrue(args.length() < 700, "截断后长度应远小于原文 2000，实际 " + args.length());
        assertTrue(args.contains("[truncated"));
    }
}
