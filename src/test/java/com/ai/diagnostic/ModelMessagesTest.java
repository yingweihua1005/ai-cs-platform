package com.ai.diagnostic;

import com.ai.config.DiagnosticSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 只测 JSON 分片合并与边界，不替代在线模型验证。
 * @author ai-cs-platform
 */
class ModelMessagesTest {
    @Test
    void assembleArgumentsAndKeepMessageValues() {
        var capture = new ModelMessages();
        var call = capture.start(3, """
                {"messages":[{"role":"user","content":"原文 12345678901","reasoning_content":"hidden"}]}
                """);
        call.accept("""
                {"choices":[{"delta":{"role":"assistant","reasoning_content":"hidden",
                "tool_calls":[{"index":0,"id":"abc","type":"function","function":{"name":"read","arguments":"{"}}]}}]}
                """);
        call.accept("""
                {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}
                """);
        var first = capture.freeze().at("/3/0");
        assertEquals("原文 12345678901", first.at("/messages/0/content").textValue());
        assertFalse(first.toString().contains("hidden"));
        assertEquals("{}", first.at("/output/message/tool_calls/0/function/arguments").textValue());
        assertEquals("tool_calls", first.at("/output/finish_reason").textValue());
        assertNull(capture.start(3, "{}"));
    }

    @Test
    void rejectLargeInputsAndIsolateRetries() {
        var capture = new ModelMessages();
        capture.start(1, "x".repeat(262145));
        var retry = capture.start(1, "{\"messages\":[]}");
        retry.accept("""
                {"choices":[{"message":{"role":"assistant","content":"完成"},"finish_reason":"stop"}]}
                """);
        var result = capture.freeze();
        assertEquals("LIMIT", result.at("/1/0/problem").textValue());
        assertEquals("完成", result.at("/1/1/output/message/content").textValue());
        assertFalse(new DiagnosticSettings().modelAllowed(1L, "1"));
    }
}
