package com.ai.tool;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IdentityGuardedTool / TracedTool 单测：身份注入、fail-closed、schema 判定、traceId 注入。
 *
 * <p>用委托记录器 AgentTool 捕获实际下发的入参，断言「覆盖而非追加」语义。
 */
class IdentityGuardedToolTest {

    /** 捕获入参并返回成功结果的委托工具（测试替身仅用于包装层单测，不涉及 MCP 通信）。 */
    private static class CapturingTool implements AgentTool {
        final AtomicReference<Map<String, Object>> received = new AtomicReference<>();
        boolean called;

        @Override
        public String getName() {
            return "fake_order_tool";
        }

        @Override
        public String getDescription() {
            return "test";
        }

        @Override
        public Map<String, Object> getParameters() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("orderId", Map.of("type", "string"));
            props.put("callerToken", Map.of("type", "string"));
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("properties", props);
            return schema;
        }

        @Override
        public Map<String, Object> getOutputSchema() {
            return Map.of();
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public Boolean getStrict() {
            return null;
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            called = true;
            received.set(param.getInput());
            return Mono.just(ToolResultBlock.text("ok").withState(ToolResultState.SUCCESS));
        }
    }

    /** 无 callerToken 字段的工具（非身份保护）。 */
    private static final class PlainTool extends CapturingTool {
        @Override
        public Map<String, Object> getParameters() {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("properties", Map.of("city", Map.of("type", "string")));
            return schema;
        }
    }

    @Test
    void needsGuardShouldDependOnSchemaNotName() {
        // schema 含 callerToken → 需要身份注入；不含 → 不需要。判定与工具名无关（红线：无工具名清单）
        assertTrue(IdentityGuardedTool.needsGuard(new CapturingTool()));
        assertFalse(IdentityGuardedTool.needsGuard(new PlainTool()));
    }

    /** AT-MCP-04：只改模型视图，复用原始 Schema 的其他 Agent 仍然能够判定身份保护。 */
    @Test
    void atMcp04ShouldHideCallerTokenWithoutMutatingSourceSchema() {
        Map<String, Object> schema = Map.of("properties", Map.of("orderId", Map.of(), "callerToken", Map.of()),
                "required", List.of("orderId", "callerToken"), "additionalProperties", false);
        AgentTool original = new CapturingTool() {
            @Override
            public Map<String, Object> getParameters() {
                return schema;
            }
        };
        AgentTool wrapped = new TracedTool(new IdentityGuardedTool(original, "s"));
        assertEquals(Map.of("orderId", Map.of()), wrapped.getParameters().get("properties"));
        assertEquals(List.of("orderId"), wrapped.getParameters().get("required"));
        assertEquals(false, wrapped.getParameters().get("additionalProperties"));
        assertTrue(IdentityGuardedTool.needsGuard(original));
        assertEquals(List.of("orderId", "callerToken"), schema.get("required"));
    }

    @Test
    void missingIdentityShouldFailClosed() {
        // 无身份上下文：拒绝调用（DENIED），绝不放行到 MCP
        CapturingTool inner = new CapturingTool();
        IdentityGuardedTool guard = new IdentityGuardedTool(inner, "s");
        ToolResultBlock result = guard.callAsync(ToolCallParam.builder()
                .input(Map.of("orderId", "X")).build()).block();
        assertFalse(inner.called, "fail-closed 下不得触达真实工具");
        assertEquals(ToolResultState.DENIED, result.getState());
    }

    @Test
    void injectedTokenShouldOverrideModelProvidedValue() {
        // 模型填了伪造 callerToken → 平台签名令牌覆盖之；userId 从 ctx 纯净值取
        CapturingTool inner = new CapturingTool();
        IdentityGuardedTool guard = new IdentityGuardedTool(inner, "s");
        RuntimeContext ctx = RuntimeContext.builder().userId("9:7").sessionId("s1").build();
        ctx.put("userId", "7");
        guard.callAsync(ToolCallParam.builder()
                .input(Map.of("orderId", "X", "callerToken", "forged"))
                .runtimeContext(ctx).build()).block();
        // 覆盖语义：收到的 callerToken 是签名值，不是模型给的 forged
        assertEquals(CallerTokenSigner.sign("7", "s"), inner.received.get().get("callerToken"));
    }

    @Test
    void compositeUserIdShouldStripTenantPrefix() {
        // ctx 无纯净 userId 时从复合值 tenant:userId 剥离前缀（MCP 契约是纯数字）
        CapturingTool inner = new CapturingTool();
        IdentityGuardedTool guard = new IdentityGuardedTool(inner, "s");
        RuntimeContext ctx = RuntimeContext.builder().userId("3:42").sessionId("s1").build();
        guard.callAsync(ToolCallParam.builder()
                .input(Map.of("orderId", "X")).runtimeContext(ctx).build()).block();
        assertEquals(CallerTokenSigner.sign("42", "s"), inner.received.get().get("callerToken"));
    }

    @Test
    void tracedToolShouldInjectTurnIdWhenPresent() {
        // 有 turnId：注入 traceId（覆盖模型值）
        CapturingTool inner = new CapturingTool();
        TracedTool traced = new TracedTool(inner);
        RuntimeContext ctx = RuntimeContext.builder().userId("1:1").sessionId("s").build();
        ctx.put("turnId", 123L);
        traced.callAsync(ToolCallParam.builder()
                .input(Map.of("orderId", "X", "traceId", "model-guess"))
                .runtimeContext(ctx).build()).block();
        assertEquals("123", inner.received.get().get("traceId"));
    }

    @Test
    void tracedToolShouldPassThroughWithoutTurnId() {
        // 无 turnId（离线评测等场景）：原样透传，不注入
        CapturingTool inner = new CapturingTool();
        TracedTool traced = new TracedTool(inner);
        ToolCallParam param = ToolCallParam.builder().input(Map.of("orderId", "X")).build();
        traced.callAsync(param).block();
        assertNull(inner.received.get().get("traceId"));
    }
}
