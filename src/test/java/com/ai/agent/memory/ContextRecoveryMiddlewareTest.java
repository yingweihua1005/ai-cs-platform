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
        t.setModelUserMessage(user);
        t.setAnswer(answer);
        t.setCreatedAt(LocalDateTime.now());
        return t;
    }

    /**
     * 热状态非空：直接放行，零数据库查询。
     *
     * <p>注意 context 必须含<b>多于本轮输入</b>的历史才算热状态——SDK 在进入中间件链之前
     * 已把本轮输入写进 state.context，故「context 非空」不是有效判据（见 needsRecovery）。
     */
    @Test
    @DisplayName("热状态非空：直接放行，零数据库查询")
    void hotStateSkipsDb() {
        RuntimeContext ctx = mock(RuntimeContext.class);
        when(ctx.getSessionId()).thenReturn("124");
        // context 含 2 条历史 + 本轮输入 1 条 = 3 条，明显多于本轮输入 → 热状态
        io.agentscope.core.state.AgentState state = io.agentscope.core.state.AgentState.builder()
                .sessionId("124").userId("1:alice")
                .context(List.of(
                        Msg.builder().role(MsgRole.USER).textContent("我叫小明").build(),
                        Msg.builder().role(MsgRole.ASSISTANT).textContent("你好小明").build(),
                        Msg.builder().role(MsgRole.USER).textContent("现在几点").build()))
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

    /**
     * 修复 7 判据：context 只含本轮输入（SDK 已写入）时必须判为冷启动并查库恢复。
     *
     * <p>这是 E2E 实测暴露的真实缺陷：旧判据「context 非空即热状态」恒为真，
     * 导致恢复功能在真实链路上从未触发（recovered 指标恒为 0）。
     */
    @Test
    @DisplayName("修复7：context 仅含本轮输入 → 判为冷启动，查库恢复")
    void contextWithOnlyCurrentInputTriggersRecovery() {
        RuntimeContext ctx = mock(RuntimeContext.class);
        when(ctx.getSessionId()).thenReturn("124");
        when(ctx.getUserId()).thenReturn("1:alice");
        // 模拟 SDK 真实时序：进入中间件链前本轮输入已写入 state.context（仅 1 条）
        Msg currentUser = Msg.builder().role(MsgRole.USER).textContent("我叫什么").build();
        io.agentscope.core.state.AgentState state = io.agentscope.core.state.AgentState.builder()
                .sessionId("124").userId("1:alice")
                .context(List.of(currentUser))
                .build();
        when(ctx.getAgentState()).thenReturn(state);
        when(turnRepository.findRecentSucceeded(124L, 1L, 10))
                .thenReturn(List.of(turn("我叫小明", "你好小明")));

        ReasoningInput input = new ReasoningInput(List.of(currentUser), null, null);
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        middleware.onReasoning(agent, ctx, input, next);

        // 关键断言：必须查库（旧判据下这里永远不查）
        verify(turnRepository).findRecentSucceeded(124L, 1L, 10);
        org.mockito.ArgumentCaptor<ReasoningInput> captor =
                org.mockito.ArgumentCaptor.forClass(ReasoningInput.class);
        verify(next).apply(captor.capture());
        List<Msg> merged = captor.getValue().messages();
        // 恢复历史 2 条 + 原 input 1 条 = 3
        assertEquals(3, merged.size());
        assertEquals(com.ai.common.UserInputTag.wrap("我叫小明"), merged.get(0).getTextContent());
        assertEquals("我叫什么", merged.get(2).getTextContent());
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
        assertEquals(com.ai.common.UserInputTag.wrap("我偏好简洁"), merged.get(0).getTextContent());
        assertEquals(MsgRole.USER, merged.get(0).getRole());
        assertEquals("好的，记住了", merged.get(1).getTextContent());
        assertEquals(MsgRole.ASSISTANT, merged.get(1).getRole());
        assertEquals(com.ai.common.UserInputTag.wrap("我叫小明"), merged.get(2).getTextContent());
        assertEquals("你好小明", merged.get(3).getTextContent());
        assertEquals("我叫什么", merged.get(4).getTextContent()); // 当前提问在最后
    }

    /**
     * 修复 6 判据一：恢复历史超 token 预算时整轮丢弃最旧轮次，保留最新轮次。
     *
     * <p>预算设 1 token：任何一轮都装不下，按「连最新一轮都超预算则完全不注入」的语义，
     * 本轮不注入任何历史。
     */
    @Test
    @DisplayName("修复6：预算连最新一轮都装不下 → 完全不注入，原样放行")
    void budgetTooSmallInjectsNothing() {
        RuntimeContext ctx = coldCtx();
        AiCsProperties properties = new AiCsProperties();
        properties.getContext().setRecoveryMaxTokens(1);
        ContextRecoveryMiddleware budgeted = new ContextRecoveryMiddleware(
                turnRepository, properties, new SimpleMeterRegistry());
        when(turnRepository.findRecentSucceeded(124L, 1L, 10))
                .thenReturn(List.of(turn("我叫小明", "你好小明")));

        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("我叫什么").build()), null, null);
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        budgeted.onReasoning(agent, ctx, input, next);

        // 预算不足：宁可无历史也不撑爆窗口 → next 拿到的仍是原 input
        verify(next).apply(input);
    }

    /**
     * 修复 6 判据二：预算充裕时不裁剪，行为与修复前一致（防止预算改造引入回归）。
     */
    @Test
    @DisplayName("修复6：预算充裕 → 全量注入，不裁剪")
    void ampleBudgetKeepsAllTurns() {
        RuntimeContext ctx = coldCtx();
        AiCsProperties properties = new AiCsProperties();
        properties.getContext().setRecoveryMaxTokens(100_000);
        ContextRecoveryMiddleware budgeted = new ContextRecoveryMiddleware(
                turnRepository, properties, new SimpleMeterRegistry());
        when(turnRepository.findRecentSucceeded(124L, 1L, 10))
                .thenReturn(List.of(
                        turn("我偏好简洁", "好的，记住了"),
                        turn("我叫小明", "你好小明")));

        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("我叫什么").build()), null, null);
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        budgeted.onReasoning(agent, ctx, input, next);

        org.mockito.ArgumentCaptor<ReasoningInput> captor =
                org.mockito.ArgumentCaptor.forClass(ReasoningInput.class);
        verify(next).apply(captor.capture());
        // 4 条历史 + 1 条当前 = 5，一条都没被裁掉
        assertEquals(5, captor.getValue().messages().size());
    }

    /**
     * 修复 6 判据三：预算只够最新一轮时，丢弃最旧轮且<b>整轮</b>丢弃（问答对不被劈开）。
     */
    @Test
    @DisplayName("修复6：预算只够最新一轮 → 整轮丢弃最旧轮，问答对完整")
    void budgetDropsOldestWholeTurn() {
        RuntimeContext ctx = coldCtx();
        AiCsProperties properties = new AiCsProperties();
        // 先用一个宽预算测出「最新一轮」的真实 token 数，再据此设一个只够它的预算。
        properties.getContext().setRecoveryMaxTokens(100_000);
        ContextRecoveryMiddleware probe = new ContextRecoveryMiddleware(
                turnRepository, properties, new SimpleMeterRegistry());
        Turn oldTurn = turn("我偏好简洁的回答风格请务必遵守", "好的我记住了，以后都会简洁作答");
        Turn newTurn = turn("我叫小明", "你好小明");
        when(turnRepository.findRecentSucceeded(124L, 1L, 10)).thenReturn(List.of(oldTurn, newTurn));

        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("我叫什么").build()), null, null);
        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> nextProbe = mock(Function.class);
        when(nextProbe.apply(any())).thenReturn(Flux.empty());
        probe.onReasoning(agent, ctx, input, nextProbe);
        org.mockito.ArgumentCaptor<ReasoningInput> cap =
                org.mockito.ArgumentCaptor.forClass(ReasoningInput.class);
        verify(nextProbe).apply(cap.capture());
        List<Msg> all = cap.getValue().messages();
        // all = [old.user, old.answer, new.user, new.answer, current]
        int newTurnTokens = io.agentscope.harness.agent.memory.compaction.TokenCounterUtil
                .calculateToken(List.of(all.get(2), all.get(3)));
        int oldTurnTokens = io.agentscope.harness.agent.memory.compaction.TokenCounterUtil
                .calculateToken(List.of(all.get(0), all.get(1)));
        // 只够最新一轮：预算 = 最新轮 token + 1，保证旧轮一定装不下
        assertTrue(oldTurnTokens > 0 && newTurnTokens > 0, "token 计数应大于 0");
        properties.getContext().setRecoveryMaxTokens(newTurnTokens + 1);
        ContextRecoveryMiddleware budgeted = new ContextRecoveryMiddleware(
                turnRepository, properties, new SimpleMeterRegistry());

        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());
        budgeted.onReasoning(agent, ctx, input, next);

        org.mockito.ArgumentCaptor<ReasoningInput> captor =
                org.mockito.ArgumentCaptor.forClass(ReasoningInput.class);
        verify(next).apply(captor.capture());
        List<Msg> merged = captor.getValue().messages();
        // 只剩最新一轮（2 条）+ 当前 1 条 = 3；旧轮的 user/answer 必须成对消失
        assertEquals(3, merged.size());
        assertEquals(com.ai.common.UserInputTag.wrap("我叫小明"), merged.get(0).getTextContent());
        assertEquals(MsgRole.USER, merged.get(0).getRole());
        assertEquals("你好小明", merged.get(1).getTextContent());
        assertEquals(MsgRole.ASSISTANT, merged.get(1).getRole());
        assertEquals("我叫什么", merged.get(2).getTextContent());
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

    /**
     * 修复 6 判据四（order 语义）：四个中间件的 order 必须构成
     * 「恢复(5) → 压缩(4) → 召回(3) → 摘要(2)」的执行序。
     *
     * <p>SDK 语义：order 越大越靠外层、越先执行（{@code MiddlewareBase} Javadoc +
     * {@code ReActAgent.build()} 的 {@code sort(comparingInt(order).reversed())}）。
     * 这里直接断言数值关系，防止后人再次按「数字大 = 靠后」的直觉写反。
     */
    @Test
    @DisplayName("修复6：order 满足 恢复 > 压缩 > 召回 > 摘要，且守卫在 SDK 兜底 hook(1) 外层")
    void orderSemanticsMatchDesignIntent() {
        int recovery = new ContextRecoveryMiddleware(
                mock(TurnRepository.class), new AiCsProperties(), new SimpleMeterRegistry()).order();
        int summary = new com.ai.memory.SessionSummaryInjectionMiddleware(
                mock(com.ai.service.SessionSummaryQueryService.class), new AiCsProperties(),
                mock(org.springframework.data.redis.core.StringRedisTemplate.class),
                mock(com.ai.service.MemoryDiagnosticsService.class),
                new SimpleMeterRegistry()).order();

        // 恢复必须最先执行（注入历史先于压缩守卫可见）
        assertEquals(5, recovery, "冷启动恢复必须是全链最外层");
        // 摘要必须最后注入（不被本轮压缩改写）
        assertEquals(2, summary, "摘要注入必须排在压缩与召回之后");
        // 两者都必须在 SDK 应急兜底 hook（order=1）外层，否则本轮不受平台守卫约束
        assertTrue(recovery > 1 && summary > 1, "平台中间件必须位于 SDK 兜底 hook 外层");
    }

    /**
     * 修复 6 判据五（运行期证据）：用 SDK 真实的 {@link io.agentscope.core.middleware.MiddlewareChain}
     * 跑一遍，确认「order 大者先执行」不是仅凭 Javadoc 的推断。
     *
     * <p>做法：按 {@code ReActAgent.build()} 的同一排序规则
     * （{@code sort(comparingInt(order).reversed())}）排好中间件，交给 SDK 的链构建器，
     * 用四个只记录序号的探针中间件跑出真实执行序并断言。
     */
    @Test
    @DisplayName("修复6：SDK 真实链路下 order 降序即执行序（恢复最先、摘要最后）")
    void sdkChainExecutesHigherOrderFirst() {
        // 探针中间件：只把自身标签追加进执行轨迹，然后原样放行。
        List<String> trace = new ArrayList<>();
        List<io.agentscope.core.middleware.MiddlewareBase> probes = List.of(
                probe("recovery", 5, trace), probe("compaction", 4, trace),
                probe("recall", 3, trace), probe("summary", 2, trace));

        // 复刻 SDK 的排序：order 降序（ReActAgent.java build() 内
        // middlewares.sort(Comparator.comparingInt(MiddlewareBase::order).reversed())）
        List<io.agentscope.core.middleware.MiddlewareBase> sorted = new ArrayList<>(probes);
        sorted.sort(java.util.Comparator
                .comparingInt(io.agentscope.core.middleware.MiddlewareBase::order).reversed());

        io.agentscope.core.middleware.ReasoningInput input = new io.agentscope.core.middleware
                .ReasoningInput(List.of(), null, null);
        io.agentscope.core.middleware.MiddlewareChain.build(
                        sorted, agent, RuntimeContext.empty(),
                        io.agentscope.core.middleware.MiddlewareBase::onReasoning,
                        in -> {
                            trace.add("model");
                            return Flux.empty();
                        })
                .apply(input);

        // 断言真实执行序：order 大者先执行，模型在最内层最后被调用
        assertEquals(List.of("recovery", "compaction", "recall", "summary", "model"), trace);
    }

    /** 构造只记录执行序的探针中间件。 */
    private io.agentscope.core.middleware.MiddlewareBase probe(
            String tag, int order, List<String> trace) {
        return new io.agentscope.core.middleware.MiddlewareBase() {
            @Override
            public int order() {
                return order;
            }

            @Override
            public Flux<AgentEvent> onReasoning(Agent a, RuntimeContext c,
                                                io.agentscope.core.middleware.ReasoningInput in,
                                                Function<io.agentscope.core.middleware.ReasoningInput,
                                                        Flux<AgentEvent>> next) {
                trace.add(tag);
                return next.apply(in);
            }
        };
    }

    @Test
    @DisplayName("修复8：Reactor 线程无 ThreadLocal 身份时，恢复查询显式建立租户上下文并在 finally 清理")
    void recoveryQueryEstablishesTenantContextAndCleansUp() {
        // 模拟真实链路：Reactor 线程上 TenantContext 为空（Web 过滤器身份不跨线程传播）
        com.ai.common.TenantContext.clear();
        final Long[] tenantSeenAtQuery = new Long[1];
        when(turnRepository.findRecentSucceeded(124L, 1L, 10)).thenAnswer(invocation -> {
            // 在 repository 被调用的瞬间采样 ThreadLocal——这是租户拦截器真正读值的时刻
            tenantSeenAtQuery[0] = com.ai.common.TenantContext.currentTenantId();
            return List.of(turn("我叫小明", "你好小明"));
        });
        RuntimeContext ctx = coldCtx();
        ReasoningInput input = new ReasoningInput(
                List.of(Msg.builder().role(MsgRole.USER).textContent("我叫什么").build()), null, null);

        @SuppressWarnings("unchecked")
        Function<ReasoningInput, Flux<AgentEvent>> next = mock(Function.class);
        when(next.apply(any())).thenReturn(Flux.empty());

        middleware.onReasoning(agent, ctx, input, next);

        // 查询发生的那一刻租户身份已建立（否则 MyBatis-Plus 拦截器改写 SQL 导致 0 行）
        assertEquals(1L, tenantSeenAtQuery[0].longValue());
        // 返回后身份已清理：线程池复用不会把本轮身份泄漏给下一请求（安全红线）
        org.junit.jupiter.api.Assertions.assertNull(com.ai.common.TenantContext.current());
    }
    /** 系统提示保持首位，恢复的轮次写入同一个 SDK 会话状态。 */
    @Test
    void restoresHistoryAfterSystemAndPersistsInState() {
        Msg prompt = Msg.builder().role(MsgRole.SYSTEM).textContent("系统提示").build();
        Msg question = Msg.builder().role(MsgRole.USER).textContent("本轮问题").build();
        var state = io.agentscope.core.state.AgentState.builder()
                .sessionId("124").userId("1:alice").context(List.of(question)).build();
        RuntimeContext context = RuntimeContext.builder().sessionId("124").userId("1:alice").build();
        context.setAgentState(state);
        when(turnRepository.findRecentSucceeded(124L, 1L, 10))
                .thenReturn(List.of(turn("历史提问", "历史答案"), unapprovedTurn()));

        middleware.onReasoning(agent, context, new ReasoningInput(List.of(prompt, question), null, null), input -> {
            assertEquals(List.of(MsgRole.SYSTEM, MsgRole.USER, MsgRole.ASSISTANT, MsgRole.USER),
                    input.messages().stream().map(Msg::getRole).toList());
            assertEquals(input.messages().subList(1, 4), state.getContext());
            return Flux.empty();
        }).blockLast();
        verify(turnRepository).findRecentSucceeded(124L, 1L, 10);
    }

    /** 守卫拦截轮虽然业务成功，但没有可供模型恢复的文本。 */
    private Turn unapprovedTurn() {
        Turn blocked = turn("仅供审计的原文", "安全回复");
        blocked.setModelUserMessage(null);
        return blocked;
    }

}
