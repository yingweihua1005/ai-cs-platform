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
 * <p><b>本中间件</b>在每轮推理前（order=1，先于收益守卫 order=2）检查：仅当
 * {@link RuntimeContext} 里解析出的 AgentState 缺失或上下文为空时，才查 MySQL 最近的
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
 * @author ai-cs-platform
 */
@Slf4j
public class ContextRecoveryMiddleware implements MiddlewareBase {

    private final TurnRepository turnRepository;
    private final AiCsProperties properties;
    private final Counter recoveredCounter;

    /**
     * 构造器：注入指标用于观测冷启动恢复次数（有恢复发生才 +1，热状态轮次不计）。
     */
    public ContextRecoveryMiddleware(TurnRepository turnRepository, AiCsProperties properties,
                                     MeterRegistry meterRegistry) {
        this.turnRepository = turnRepository;
        this.properties = properties;
        this.recoveredCounter = meterRegistry.counter("aics.context.recovered");
    }

    /** order=1：先于收益守卫（order=2）与长期记忆召回（order=3）执行。 */
    @Override
    public int order() {
        return 1;
    }

    /**
     * 每轮推理前的恢复入口（SDK MiddlewareBase 钩子）。
     *
     * <p>流程：解析会话/身份 → 已有非空上下文则直接放行（零 DB 查询）→ 否则查 MySQL 最近
     * 成功轮次 → 重建为正序 Msg 列表 → 前置进 ReasoningInput.messages() 构造新 input → 放行。
     * 任何异常都走 {@code next.apply(input)}，恢复失败绝不影响主对话链路。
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
        if (state != null && state.getContext() != null && !state.getContext().isEmpty()) {
            // 热状态命中：零查询、零注入，这是绝大多数正常轮次的路径
            return next.apply(input);
        }
        long tenantId = resolveTenantId(rc);
        int limit = properties.getContext().getRecoveryTurnLimit();
        List<Msg> history;
        try {
            List<Turn> turns = turnRepository.findRecentSucceeded(
                    parseSessionId(sessionId), tenantId, limit);
            history = rebuildMessages(turns);
        } catch (Exception e) {
            // 恢复是尽力而为：DB 故障不该阻断对话，按空上下文继续（fail-open 于恢复子系统，
            // 但主链的 Redis fail-closed 在更上层已经保证，不会变成无状态裸聊）
            log.warn("会话状态冷启动恢复失败，按空上下文继续：session={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return next.apply(input);
        }
        if (history.isEmpty()) {
            // 库里也没有可恢复的成功轮次：首次提问的正常情况，无需注入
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
            log.info("会话状态冷启动恢复完成：session={} tenant={} turns={} restoredMsgs={}",
                    sessionId, tenantId, history.size() / 2, history.size());
            return next.apply(new ReasoningInput(merged, input.tools(), input.options()));
        } catch (Exception e) {
            // 注入异常同样降级：不因恢复失败打断本轮
            log.warn("会话状态恢复注入失败，按原上下文继续：session={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return next.apply(input);
        }
    }

    /**
     * 把 SUCCEEDED 轮次重建为时间正序的 user/assistant 消息对。
     *
     * <p>每轮一条 user + 一条 assistant；answer 可能为空（降级/兜底轮次），空 answer 跳过，
     * 避免往上下文注入空助手消息干扰模型。
     */
    private List<Msg> rebuildMessages(List<Turn> turns) {
        List<Msg> msgs = new ArrayList<>(turns.size() * 2);
        for (Turn turn : turns) {
            if (turn.getUserMessage() != null && !turn.getUserMessage().isBlank()) {
                msgs.add(Msg.builder().role(MsgRole.USER).textContent(turn.getUserMessage()).build());
            }
            if (turn.getAnswer() != null && !turn.getAnswer().isBlank()) {
                msgs.add(Msg.builder().role(MsgRole.ASSISTANT).textContent(turn.getAnswer()).build());
            }
        }
        return msgs;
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
