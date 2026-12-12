package com.ai.agent.memory;

import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.entity.Turn;
import com.ai.repository.TurnRepository;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

/**
 * 会话状态冷启动恢复中间件（2026-12-12 修复 2）。
 *
 * <p><b>问题</b>：ai-cs-platform 的短期记忆只存在 Redis（{@code RedisAgentStateStore}）。
 * 一旦 Redis 单键被驱逐/过期，会话上下文即丢失，用户续问时模型没有历史，答非所问。
 * 而 MySQL 的 {@code turn} 表保存了每一轮真实的 userMessage/answer——这是现成的事实源，
 * 此前却没有「从 turn 重建 AgentState」的回灌路径。
 *
 * <p><b>本中间件</b>在每轮推理前（order=5，全链最外层，先于收益守卫 order=4 与长期记忆
 * 召回 order=3）检查：仅当 {@code state.context} 中<b>除本轮输入外没有任何历史</b>时
 * （冷启动，见 {@link #needsRecovery} 的判据说明），才查 MySQL 最近的
 * SUCCEEDED 轮次，按时间正序重建 user/assistant 消息，<b>前置进 ReasoningInput.messages()</b>
 * 注入本轮模型输入。注意<b>不能</b>用 {@code rc.setAgentState()}——SDK 的
 * buildMergedRuntimeContext 会复制 RuntimeContext，middleware 对 ctx 的修改读不回来。
 * <b>正常热状态轮次零数据库查询</b>——避免给每次对话平白增加一次 DB 往返。
 *
 * <p><b>失败降级</b>：DB 查询异常只 WARN + 不注入，对话以空上下文继续（不阻断主链）；
 * Redis 整体不可用时会话租约也取不到，请求在更上层即 fail-closed，本中间件不造
 * 「无 Redis 也能聊」的假链路。
 *
 * <p><b>多实例</b>：本中间件无状态，恢复读的是共享 MySQL、注入的是 SDK 管理的共享 state，
 * 单例可安全并发。恢复条数有界配置（{@code ai.cs.context.recovery-turn-limit}），防注入超限。
 *
 * <p><b>token 硬上限（2026-12-12 修复 6）</b>：条数上限不足以防爆窗——客服单轮答复可以很长，
 * 10 轮累积足以超过压缩触发阈值。故另有 {@code ai.cs.context.recovery-max-tokens} 硬预算，
 * 从最新轮往旧累加，超预算的整轮丢弃；连最新一轮都超预算则<b>完全不注入</b>并告警
 * （宁可无历史，不可单轮撑爆模型窗口）。注意本上限与压缩守卫是<b>两道独立防线</b>：
 * 守卫只在超 32k 才动手，32k 以内仍靠本上限约束。
 *
 * @author ai-cs-platform
 */
@Slf4j
public class ContextRecoveryMiddleware implements MiddlewareBase {

    private final TurnRepository turnRepository;
    private final AiCsProperties properties;
    private final Counter recoveredCounter;
    private final Counter truncatedCounter;

    /**
     * 构造器：注入指标用于观测冷启动恢复次数（有恢复发生才 +1，热状态轮次不计）。
     *
     * @param turnRepository  轮次仓储（读 MySQL 最近 SUCCEEDED 轮次）
     * @param properties      平台配置（恢复条数上限 / 恢复 token 预算）
     * @param meterRegistry   指标注册中心
     */
    public ContextRecoveryMiddleware(TurnRepository turnRepository, AiCsProperties properties,
                                     MeterRegistry meterRegistry) {
        this.turnRepository = turnRepository;
        this.properties = properties;
        this.recoveredCounter = meterRegistry.counter("aics.context.recovered");
        // 因 token 预算裁剪了历史轮次（或整批放弃注入）时 +1，用于观测「恢复被预算约束」的频次。
        this.truncatedCounter = meterRegistry.counter("aics.context.recovery.truncated");
    }

    /**
     * order=5：全链最外层，<b>最先</b>执行。
     *
     * <p>SDK 语义（{@code MiddlewareBase} Javadoc + {@code ReActAgent.build()} 的
     * {@code sort(comparingInt(order).reversed())}）：<b>order 越大越靠外层、越先执行</b>。
     * 本中间件必须排在压缩守卫（4）、长期记忆召回（3）、摘要注入（2）之前——它注入的历史
     * 要先进 input.messages()，压缩守卫才看得到并纳入保护。
     *
     * <p>此前误设为 1（最内层、最后执行），导致恢复的历史绕过压缩守卫，属实际缺陷。
     */
    @Override
    public int order() {
        return 5;
    }

    /**
     * 每轮推理前的恢复入口（SDK MiddlewareBase 钩子）。
     *
     * <p>流程：解析会话/身份 → 判冷启动（见 {@link #needsRecovery}）→ 热状态直接放行（零 DB 查询）
     * → 否则查 MySQL 最近成功轮次 → 重建为正序 Msg 列表 → 前置进 ReasoningInput.messages()
     * 构造新 input → 放行。任何异常都走 {@code next.apply(input)}，恢复失败绝不影响主对话链路。
     *
     * @return 原始事件流；恢复成功时返回的流使用前置了历史消息的新 input
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        final RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        String sessionId = rc.getSessionId();
        if (sessionId == null || "default".equals(sessionId)) {
            // 无有效会话（SDK 兜底上下文）：无从查库，直接放行
            return next.apply(input);
        }
        AgentState state = RuntimeContext.resolveAgentState(rc, agent);
        if (!needsRecovery(state, input)) {
            // 热状态命中：零查询、零注入，这是绝大多数正常轮次的路径
            return next.apply(input);
        }
        long tenantId = resolveTenantId(rc);
        int limit = properties.getContext().getRecoveryTurnLimit();
        List<Msg> history;
        int totalMsgs = 0;
        int droppedMsgs = 0;
        // ⚠️ 中间件运行在 Reactor 线程（E2E 实测为 boundedElastic-2），Web 过滤器在请求线程
        // 设置的 TenantContext ThreadLocal 不会跨线程传播。而 MyBatis-Plus 的
        // TenantLineInnerInterceptor.getTenantId() 正是从该 ThreadLocal 取值——不显式建立身份，
        // turn 查询会被租户条件改写（实测 dbTurns=0，直查 SQL 却有 7 条），恢复功能等于死的。
        // 保存旧值并在 finally 恢复（而非盲目 clear）：既满足「ThreadLocal 必须 finally 清理」
        // 红线，又不覆盖可能存在的上层身份；线程池复用时不会把身份泄漏到下一请求。
        TenantContext.Identity previousIdentity = TenantContext.current();
        try {
            TenantContext.set(tenantId, rc.getUserId());
            List<Turn> turns = turnRepository.findRecentSucceeded(
                    parseSessionId(sessionId), tenantId, limit);
            // 按轮次分组重建（保留轮边界），预算裁剪必须整轮丢弃，不能把问答对劈开。
            List<List<Msg>> turnMsgs = rebuildTurnMessages(turns);
            int maxTokens = resolveRecoveryMaxTokens();
            history = applyTokenBudget(turnMsgs, maxTokens);
            totalMsgs = turnMsgs.stream().mapToInt(List::size).sum();
            droppedMsgs = totalMsgs - history.size();
        } catch (Exception e) {
            // 恢复是尽力而为：DB 故障不该阻断对话，按空上下文继续（fail-open 于恢复子系统，
            // 但主链的 Redis fail-closed 在更上层已经保证，不会变成无状态裸聊）
            log.warn("会话状态冷启动恢复失败，按空上下文继续：session={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return next.apply(input);
        } finally {
            // ThreadLocal 红线：恢复旧身份或清理，绝不让本轮临时身份污染复用线程。
            if (previousIdentity == null) {
                TenantContext.clear();
            } else {
                TenantContext.set(previousIdentity.getTenantId(), previousIdentity.getUserId());
            }
        }
        if (droppedMsgs > 0) {
            // 预算裁剪确实发生：记指标 + WARN，用于观测「条数够但 token 超预算」的真实分布。
            // 放在空判断之前——「整批被预算丢弃」也必须告警，不能静默当成首次提问。
            truncatedCounter.increment();
            log.warn("冷启动恢复受 token 预算裁剪：session={} tenant={} droppedMsgs={} keptMsgs={}",
                    sessionId, tenantId, droppedMsgs, history.size());
        }
        if (history.isEmpty()) {
            // 库里没有可恢复的成功轮次（首次提问的正常情况），或整批超预算被丢弃：
            // 两种都不注入，按原上下文继续。绝不为了「有历史」而塞超预算内容。
            return next.apply(input);
        }
        try {
            // ⚠️ 关键：不能改 rc.setAgentState()——SDK 的 buildMergedRuntimeContext 会复制
            // RuntimeContext， middleware 里对 ctx 的修改读不回来（见 MemoryRecallMiddleware 同款踩坑）。
            // 正确做法是把恢复的历史消息前置进 ReasoningInput.messages()，构造新 input 传给 next，
            // 这样恢复的上下文必然进入本轮模型输入。
            List<Msg> merged = new ArrayList<>(history);
            if (input.messages() != null) {
                merged.addAll(input.messages());
            }
            recoveredCounter.increment();
            log.info("会话状态冷启动恢复完成：session={} tenant={} restoredMsgs={} droppedMsgs={}",
                    sessionId, tenantId, history.size(), droppedMsgs);
            return next.apply(new ReasoningInput(merged, input.tools(), input.options()));
        } catch (Exception e) {
            // 注入异常同样降级：不因恢复失败打断本轮
            log.warn("会话状态恢复注入失败，按原上下文继续：session={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return next.apply(input);
        }
    }

    /**
     * 判断本轮是否需要冷启动恢复。
     *
     * <p><b>为什么不能用「context 非空」</b>（2026-12-12 E2E 实测发现的缺陷）：
     * SDK 的 {@code ReActAgent.doCallInner} 在进入 ReAct 循环、构建中间件链<b>之前</b>
     * 就调用 {@code addToContext(msgs)} 把本轮输入写进了 {@code state.context}。
     * 因此任何中间件看到的 context 至少含本轮提问——「context 非空即热状态」恒为真，
     * 冷启动恢复在真实链路上<b>从未触发过</b>（实测 recovered=0，且答案答不出历史）。
     *
     * <p><b>正确判据</b>：context 中除本轮输入外是否还有历史消息。
     * 做法是数一数 context 里「不是本轮输入」的消息数：
     * <ul>
     *   <li>state 为 null / context 为 null → 需要恢复（首次提问时 DB 查不到，不注入，无副作用）；</li>
     *   <li>context 中除本轮输入外仍有消息 → 热状态命中，不恢复；</li>
     *   <li>context 中只有本轮输入（或为空）→ 冷启动，需要从 MySQL 恢复。</li>
     * </ul>
     *
     * <p>本轮输入的识别用「条数」而非「内容比对」：本轮输入已在 context 末尾，
     * 且 SDK 可能对消息做包装（如 {@code <user_input>} 标签），内容比对不可靠；
     * 而「context 条数 &le; 本轮输入条数」是稳定的结构性判据。
     * 多出的 0 条边界：本轮输入尚未进 context 的异常时序下，context 为空同样判为冷启动，安全。
     *
     * @param state SDK 解析出的当前会话状态（可能为 null）
     * @param input 本轮推理输入（其 messages 已在本轮被 SDK 写入 state.context）
     * @return true=需要从 MySQL 恢复历史；false=热状态命中，零查询放行
     */
    private boolean needsRecovery(AgentState state, ReasoningInput input) {
        if (state == null || state.getContext() == null || state.getContext().isEmpty()) {
            // 状态整体缺失：冷启动（首次提问时 DB 无记录，查不到就不注入）
            return true;
        }
        int ctxSize = state.getContext().size();
        int inputSize = input.messages() == null ? 0 : input.messages().size();
        // context 条数不超过本轮输入条数 ⇒ 除本轮外没有任何历史 ⇒ 冷启动
        return ctxSize <= inputSize;
    }

    /**
     * 把 SUCCEEDED 轮次重建为<b>按轮分组</b>的时间正序 user/assistant 消息。
     *
     * <p>每轮一条 user + 一条 assistant；answer 可能为空（降级/兜底轮次），空 answer 跳过，
     * 避免往上下文注入空助手消息干扰模型。分组而非拉平，是为了让 token 预算裁剪能整轮丢弃
     * ——劈开问答对会让模型看到「没有问题的回答」，比少几轮历史更有害。
     *
     * @param turns 时间正序（最旧在前）的成功轮次
     * @return 与 turns 等长的分组列表，空轮次对应空组
     */
    private List<List<Msg>> rebuildTurnMessages(List<Turn> turns) {
        List<List<Msg>> groups = new ArrayList<>(turns.size());
        for (Turn turn : turns) {
            List<Msg> pair = new ArrayList<>(2);
            if (turn.getUserMessage() != null && !turn.getUserMessage().isBlank()) {
                pair.add(Msg.builder().role(MsgRole.USER).textContent(turn.getUserMessage()).build());
            }
            if (turn.getAnswer() != null && !turn.getAnswer().isBlank()) {
                pair.add(Msg.builder().role(MsgRole.ASSISTANT).textContent(turn.getAnswer()).build());
            }
            groups.add(pair);
        }
        return groups;
    }

    /**
     * 按 token 预算裁剪恢复历史：<b>从最新轮往旧累加</b>，超预算即停，整轮丢弃。
     *
     * <p>为什么从新往旧：近期轮次对当前提问的指代消解价值最高，牺牲最旧轮次代价最小。
     * <p>为什么整轮丢：见 {@link #rebuildTurnMessages}——问答对必须同进同出。
     * <p>为什么不用累计值一次性截断：单轮答复可能极长，用「最新一轮 + 预算」取交集才能保证
     * 注入内容体积确定有界，这是本方法存在的全部意义（压缩守卫在 32k 以下不会兜底）。
     *
     * @param turnMsgs  按轮分组的历史消息（时间正序）
     * @param maxTokens 恢复注入的 token 硬预算；&lt;=0 视为不限制（仅调试用，生产必配）
     * @return 预算内的时间正序扁平消息列表；连最新一轮都超预算时返回空列表
     */
    private List<Msg> applyTokenBudget(List<List<Msg>> turnMsgs, int maxTokens) {
        if (maxTokens <= 0) {
            // 未配置预算：退化为全量注入（保持既有行为，不静默改变语义）
            return turnMsgs.stream().flatMap(List::stream).toList();
        }
        // 从最新轮开始向前累加，记录「还能装下几轮」。
        int keepFromIndex = turnMsgs.size();
        int accTokens = 0;
        for (int i = turnMsgs.size() - 1; i >= 0; i--) {
            List<Msg> pair = turnMsgs.get(i);
            if (pair.isEmpty()) {
                // 空轮次（user/answer 都为空）：不占预算，直接视为可保留
                keepFromIndex = i;
                continue;
            }
            int pairTokens = TokenCounterUtil.calculateToken(pair);
            if (accTokens + pairTokens > maxTokens) {
                // 再加这一轮就超预算：到此为止，更旧的轮次全部丢弃。
                break;
            }
            accTokens += pairTokens;
            keepFromIndex = i;
        }
        // keepFromIndex 之前的轮次全部丢弃；它之后（含）的按原正序拼平。
        List<Msg> kept = new ArrayList<>();
        for (int i = keepFromIndex; i < turnMsgs.size(); i++) {
            kept.addAll(turnMsgs.get(i));
        }
        return kept;
    }

    /**
     * 解析恢复注入的 token 硬预算。
     *
     * <p>取值优先级：显式配置 {@code ai.cs.context.recovery-max-tokens}；未配置（null）时
     * 回落到压缩守卫的 keep-tokens——「恢复进来的原文」与「压缩后保留的原文」是同一性质
     * 的近期原文带宽，用同一个预算口径最自洽，且保证恢复体积 &lt; 压缩触发阈值。
     *
     * @return token 预算；两者都不可用时返回 0（不限制）
     */
    private int resolveRecoveryMaxTokens() {
        Integer configured = properties.getContext().getRecoveryMaxTokens();
        if (configured != null) {
            return configured;
        }
        Integer keepTokens = properties.getCompaction() != null
                ? properties.getCompaction().getKeepTokens() : null;
        return keepTokens != null ? keepTokens : 0;
    }

    /** 从复合身份 "tenantId:userId" 拆出租户段；拆不出时回退到 TenantContext（调度/异步场景）。 */
    private long resolveTenantId(RuntimeContext rc) {
        String userKey = rc.getUserId();
        if (userKey != null) {
            int sep = userKey.indexOf(':');
            if (sep > 0) {
                try {
                    return Long.parseLong(userKey.substring(0, sep));
                } catch (NumberFormatException ignored) {
                    // 非数字租户段：落到 TenantContext 兜底
                }
            }
        }
        return TenantContext.currentTenantId() == null ? 0L : TenantContext.currentTenantId();
    }

    /** sessionId 形如 "123" 或 "123:mix:XXX"：数字主键取冒号前段，取不到返回 -1（查不到数据）。 */
    private long parseSessionId(String sessionId) {
        String numeric = sessionId.contains(":") ? sessionId.substring(0, sessionId.indexOf(':')) : sessionId;
        try {
            return Long.parseLong(numeric);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
