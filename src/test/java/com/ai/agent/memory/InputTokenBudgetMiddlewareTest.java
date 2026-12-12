package com.ai.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.config.AiCsProperties;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ReasoningInput;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * 调用前输入 token 准入中间件单测（2026-12-12 修复 9）。
 *
 * <p>验证四个语义：① 未配置上限时透传（灰度）；② 超限 fail-closed、不调用 next；
 * ③ 未超限时正常放行；④ order=0 位于全链最内层。计数用 SDK 同款 TokenCounterUtil，
 * 测试通过构造足量文本触发真实计数，不 mock 计数器。
 *
 * @author ai-cs-platform
 */
class InputTokenBudgetMiddlewareTest {

    private AiCsProperties.Token tokenProps;
    private Agent agent;
    private RuntimeContext ctx;

    @BeforeEach
    void setUp() {
        tokenProps = new AiCsProperties.Token();
        agent = mock(Agent.class);
        ctx = mock(RuntimeContext.class);
        when(ctx.getSessionId()).thenReturn("124");
    }

    /** 构造含指定长度用户输入的 ReasoningInput。 */
    private ReasoningInput input(String text) {
        return new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent(text).build()), null, null);
    }

    @Test
    @DisplayName("未配置 maxInputTokens：完全透传，零计数开销影响")
    void noBudgetPassesThrough() {
        InputTokenBudgetMiddleware mw =
                new InputTokenBudgetMiddleware(tokenProps, new SimpleMeterRegistry());
        ReasoningInput in = input("x".repeat(5000));
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        mw.onReasoning(agent, ctx, in, next);

        verify(next).apply(in); // 原样透传
    }

    @Test
    @DisplayName("超限：fail-closed 返回错误流，绝不调用 next（不发模型）")
    void overBudgetFailsClosed() {
        tokenProps.setMaxInputTokens(10);
        InputTokenBudgetMiddleware mw =
                new InputTokenBudgetMiddleware(tokenProps, new SimpleMeterRegistry());
        ReasoningInput in = input("这是一段明显超过十个 token 的长文本".repeat(20));
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        Flux<AgentEvent> result = mw.onReasoning(agent, ctx, in, next);

        // Flux.error：消费时才抛，断言异常类型与实际/上限
        InputTokenBudgetExceededException ex = assertThrows(InputTokenBudgetExceededException.class,
                () -> result.blockFirst());
        assertTrue(ex.getActualTokens() > 10);
        assertEquals(10, ex.getLimitTokens());
        verify(next, never()).apply(any()); // 关键：没调用 next = 没把超限输入发给模型
    }

    @Test
    @DisplayName("未超限：正常放行到 next，不误伤")
    void withinBudgetPasses() {
        tokenProps.setMaxInputTokens(1000);
        InputTokenBudgetMiddleware mw =
                new InputTokenBudgetMiddleware(tokenProps, new SimpleMeterRegistry());
        ReasoningInput in = input("你好");
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        mw.onReasoning(agent, ctx, in, next);

        verify(next).apply(in);
    }

    @Test
    @DisplayName("order=0：位于 SDK 兜底 hook(1) 内层，全链最后执行看到最终输入")
    void orderIsInnermost() {
        InputTokenBudgetMiddleware mw =
                new InputTokenBudgetMiddleware(tokenProps, new SimpleMeterRegistry());
        assertEquals(0, mw.order());
        assertTrue(mw.order() < 1, "准入必须比 SDK 兜底 hook(1) 更内层，才能看到全部注入后的最终输入");
    }
}
