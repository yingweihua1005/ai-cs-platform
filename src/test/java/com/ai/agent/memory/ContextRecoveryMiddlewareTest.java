package com.ai.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.config.AiCsProperties;
import com.ai.entity.Turn;
import com.ai.repository.TurnRepository;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ReasoningInput;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * 会话状态冷启动恢复中间件单测（2026-12-12 修复 2）。
 *
 * <p>验证三个核心语义：① 热状态非空时零查库；② Redis 状态缺失时从 MySQL 最近成功轮次
 * 重建为正序 user/assistant 消息并前置进 ReasoningInput；③ 无可恢复轮次时不注入。
 * 用 ArgumentCaptor 捕获传给 next 的 input，断言注入消息的顺序与内容。
 *
 * @author ai-cs-platform
 */
class ContextRecoveryMiddlewareTest {

    private TurnRepository turnRepository;
    private ContextRecoveryMiddleware middleware;
    private Agent agent;

    @BeforeEach
    void setUp() {
        turnRepository = mock(TurnRepository.class);
        AiCsProperties properties = new AiCsProperties();
        agent = mock(Agent.class);
        middleware = new ContextRecoveryMiddleware(
                turnRepository, properties, new SimpleMeterRegistry());
    }

    /** 构造 mock RuntimeContext：state 返回 null 触发恢复路径。 */
    private RuntimeContext coldCtx() {
        RuntimeContext ctx = mock(RuntimeContext.class);
        when(ctx.getSessionId()).thenReturn("124");
        when(ctx.getUserId()).thenReturn("1:alice");
        when(ctx.getAgentState()).thenReturn(null);
        return ctx;
    }

    private Turn turn(String user, String answer) {
        Turn t = new Turn();
        t.setUserMessage(user);
        t.setAnswer(answer);
        t.setCreatedAt(LocalDateTime.now());
        return t;
    }

    @Test
    @DisplayName("热状态非空：直接放行，零数据库查询")
    void hotStateSkipsDb() {
        RuntimeContext ctx = mock(RuntimeContext.class);
        when(ctx.getSessionId()).thenReturn("124");
        // 一个非空 context 的 AgentState
        io.agentscope.core.state.AgentState state = io.agentscope.core.state.AgentState.builder()
                .sessionId("124").userId("1:alice")
                .context(List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()))
                .build();
        when(ctx.getAgentState()).thenReturn(state);
        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("现在几点").build()), null, null);

        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        middleware.onReasoning(agent, ctx, input, next);

        // 热状态命中：不查库
        verify(turnRepository, never()).findRecentSucceeded(anyLong(), anyLong(), anyInt());
        verify(next).apply(input); // 原样放行，input 未被替换
    }

    @Test
    @DisplayName("冷启动：从 MySQL 最近成功轮次重建为正序消息并前置进 input")
    void coldStartRestoresHistoryInOrder() {
        RuntimeContext ctx = coldCtx();
        // repository 返回按正序的最近 2 轮（每轮 user + assistant）
        when(turnRepository.findRecentSucceeded(124L, 1L, 10))
                .thenReturn(List.of(
                        turn("我偏好简洁", "好的，记住了"),
                        turn("我叫小明", "你好小明")));
        Msg currentUser = Msg.builder().role(MsgRole.USER).textContent("我叫什么").build();
        ReasoningInput input = new ReasoningInput(List.of(currentUser), null, null);

        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        middleware.onReasoning(agent, ctx, input, next);

        verify(turnRepository).findRecentSucceeded(124L, 1L, 10);
        org.mockito.ArgumentCaptor<ReasoningInput> captor =
                org.mockito.ArgumentCaptor.forClass(ReasoningInput.class);
        verify(next).apply(captor.capture());
        List<Msg> merged = captor.getValue().messages();
        // 前置 4 条历史（user/assistant × 2）+ 当前 1 条 = 5
        assertEquals(5, merged.size());
        assertEquals("我偏好简洁", merged.get(0).getTextContent());
        assertEquals(MsgRole.USER, merged.get(0).getRole());
        assertEquals("好的，记住了", merged.get(1).getTextContent());
        assertEquals(MsgRole.ASSISTANT, merged.get(1).getRole());
        assertEquals("我叫小明", merged.get(2).getTextContent());
        assertEquals("你好小明", merged.get(3).getTextContent());
        assertEquals("我叫什么", merged.get(4).getTextContent()); // 当前提问在最后
    }

    @Test
    @DisplayName("冷启动无成功轮次：不注入，原样放行")
    void coldStartNoDataPassesThrough() {
        RuntimeContext ctx = coldCtx();
        when(turnRepository.findRecentSucceeded(124L, 1L, 10)).thenReturn(List.of());
        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("第一句话").build()), null, null);

        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        middleware.onReasoning(agent, ctx, input, next);

        verify(next).apply(input);
        assertTrue(mergedUnchanged(next, input));
    }

    /** 辅助：确认 next 拿到的是原 input（无注入场景）。 */
    private boolean mergedUnchanged(Function<ReasoningInput, Flux<AgentEvent>> next, ReasoningInput expected) {
        org.mockito.ArgumentCaptor<ReasoningInput> captor =
                org.mockito.ArgumentCaptor.forClass(ReasoningInput.class);
        verify(next).apply(captor.capture());
        return captor.getValue() == expected;
    }

    @Test
    @DisplayName("DB 查询异常：降级为原样放行，不阻断主链")
    void dbFailureDegradesGracefully() {
        RuntimeContext ctx = coldCtx();
        when(turnRepository.findRecentSucceeded(anyLong(), anyLong(), anyInt()))
                .thenThrow(new RuntimeException("DB down"));
        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("你好").build()), null, null);

        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        middleware.onReasoning(agent, ctx, input, next);

        verify(next).apply(input); // 异常降级，原样放行
    }
}
