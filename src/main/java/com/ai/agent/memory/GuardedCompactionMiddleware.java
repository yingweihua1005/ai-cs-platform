package com.ai.agent.memory;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import redis.clients.jedis.JedisPooled;

/**
 * 4.2 压缩收益守卫中间件（商用级失败语义）。
 *
 * <p><b>问题背景</b>：SDK 2.0.4 的 {@code CompactionMiddleware} 在摘要调用失败时用
 * {@code (Summary unavailable)} 占位串照常提交压缩结果（{@code ConversationCompactor:375}），
 * 且没有「摘要不比原文短」判定——这正是主流框架（LangChain ≤1.3.13、已修复）认定为反模式的行为。
 * 主流共识：摘要是有副作用的写操作，失败/无收益就<b>不提交</b>，保留原上下文、告警、下轮重试。
 *
 * <p><b>本中间件</b>复用 SDK 的 {@link ConversationCompactor}（不 fork、不重写压缩逻辑），
 * 只在提交点前插三道守卫：
 * <ul>
 *   <li>G1 摘要非空且非 SDK 占位串；</li>
 *   <li>G2 压缩后 token 确实收缩至少 {@code minShrinkRatio}；</li>
 *   <li>G3 该会话连续失败次数未达熔断阈值（Redis 共享计数）。</li>
 * </ul>
 * 任一守卫不过 → <b>不调用 applyToContext</b>，原上下文完整保留（从未被改，无需快照还原），
 * WARN 指标 + 失败计数 +1；下一轮自动重试。全部通过才提交压缩结果 + 失败计数清零。
 *
 * <p><b>多实例</b>：失败计数/熔断走 Redis（{@link CompactionFailureCounter}），跨 Pod 一致；
 * 本中间件对象本身无状态，单例可安全并发。
 *
 * <p><b>装配</b>：{@code order()=4}。SDK 语义是<b>order 越大越靠外层、越先执行</b>
 * （{@code MiddlewareBase} Javadoc + {@code ReActAgent.build()} 的
 * {@code middlewares.sort(comparingInt(order).reversed())}），故本守卫的执行位置为：
 * 冷启动恢复（5）→ <b>本守卫（4）</b>→ 长期记忆召回（3）→ 摘要注入（2）→ SDK 应急兜底 hook（1）。
 * 这个顺序是必需的：恢复进来的历史必须先于本守卫可见，才能被纳入 token 保护；
 * 两个注入器必须在压缩<b>之后</b>注入，注入内容才不会被摘要改写或被 keep 带挤出。
 * SDK 侧传「常规永不触发」配置以保留应急兜底（见 design-4.2-guard.md §3.1）。
 *
 * @author ai-cs-platform
 */
@Slf4j
public class GuardedCompactionMiddleware implements MiddlewareBase {

    /** SDK 压缩占位串 1：摘要不可用（G1 守卫识别为无效摘要）。 */
    private static final String PLACEHOLDER_SUMMARY_UNAVAILABLE = "(Summary unavailable)";

    /** SDK 压缩占位串 2 前缀：压缩失败信息（G1 守卫识别为无效摘要）。 */
    private static final String PLACEHOLDER_SUMMARY_FAILED_PREFIX = "(Summarization failed:";

    /**
     * order=4：位于冷启动恢复（5）之后、两个注入器（3/2）之前、SDK 默认 hook（1）之外层。
     *
     * <p>SDK 语义：order 越大越靠外层、越先执行（{@code MiddlewareBase} Javadoc 原文
     * "2 runs before 1, and 0 runs after 1"）。此前本类写 2 时与「压缩之后注入」的两处意图
     * 叠加后实际执行序是反的，已随 2026-12-12 修复 6 统一重排。
     */
    @Override
    public int order() {
        return 4;
    }

    private final Supplier<WorkspaceManager> wsManagerRef;
    private final Model compactionModel;
    private final CompactionConfig config;
    private final CompactionFailureCounter counter;
    private final JedisPooled jedis;
    private final double minShrinkRatio;
    private final int maxConsecutiveFailures;
    private final Duration failureTtl;
    private final MeterRegistry meterRegistry;
    private final Counter submittedCounter;
    private final Counter circuitOpenCounter;
    private final Counter exceptionCounter;

    /**
     * 构造守卫中间件（生产用）：依赖由 Spring 装配，阈值全部来自 {@code ai.cs.compaction} 配置。
     *
     * <p>新增 Micrometer 指标（2026-12-12 修复 5）：此前本中间件只有 log.warn + Redis 失败计数，
     * 压缩的提交/拒绝/熔断/异常次数无法被 Prometheus 抓取——同工程其他记忆链路都有 counter，
     * 唯独压缩守卫缺观测。这里补 4 个 counter，标签只带 bounded 的 cause，不带 turn/session 防高基数。
     */
    public GuardedCompactionMiddleware(Supplier<WorkspaceManager> wsManagerRef,
                                       Model compactionModel,
                                       CompactionConfig config,
                                       CompactionFailureCounter counter,
                                       JedisPooled jedis,
                                       double minShrinkRatio,
                                       int maxConsecutiveFailures,
                                       Duration failureTtl,
                                       MeterRegistry meterRegistry) {
        this.wsManagerRef = wsManagerRef;
        this.compactionModel = compactionModel;
        this.config = config;
        this.counter = counter;
        this.jedis = jedis;
        this.minShrinkRatio = minShrinkRatio;
        this.maxConsecutiveFailures = maxConsecutiveFailures;
        this.failureTtl = failureTtl;
        this.meterRegistry = meterRegistry;
        // Micrometer 同名同标签返回同一实例，无需自己缓存（进程内 Map 违反多实例前提）。
        // cause 标签取值来自 guard() 的固定返回码（有界集合），不会打爆时间序列。
        this.submittedCounter = meterRegistry.counter("aics.compaction.submitted");
        this.circuitOpenCounter = meterRegistry.counter("aics.compaction.circuit_open");
        this.exceptionCounter = meterRegistry.counter("aics.compaction.exception");
    }

    /**
     * 拒绝计数 +1，cause 取 guard() 的返回码（no_summary_message / empty_summary /
     * placeholder_summary / no_shrink，均有界）。按 reason 动态取 counter——Micrometer 对
     * 同名同标签返回同一实例，不会因反复调用创建大量对象。
     */
    void recordReject(String cause) {
        meterRegistry.counter("aics.compaction.rejected", "cause",
                cause == null ? "unknown" : cause).increment();
    }

    /**
     * 兼容构造器（单测用）：guard() 是纯判定不触碰指标，用一个隔离的 SimpleMeterRegistry 兜底，
     * 避免为了纯逻辑测试引入 Spring 容器。生产路径一律走上面的 9 参构造器。
     */
    GuardedCompactionMiddleware(Supplier<WorkspaceManager> wsManagerRef,
                                Model compactionModel,
                                CompactionConfig config,
                                CompactionFailureCounter counter,
                                JedisPooled jedis,
                                double minShrinkRatio,
                                int maxConsecutiveFailures,
                                Duration failureTtl) {
        this(wsManagerRef, compactionModel, config, counter, jedis,
                minShrinkRatio, maxConsecutiveFailures, failureTtl, new SimpleMeterRegistry());
    }

    /**
     * 每轮推理前的压缩守卫入口（SDK MiddlewareBase 钩子，order=2 先于 SDK 默认压缩执行）。
     *
     * <p>流程：识别 ReActAgent → 解析会话与身份 → G3 熔断前置检查 → 拆出 system 消息
     * → 调 SDK {@link ConversationCompactor} 压缩 → 三道守卫判定 → 仅全部通过时替换上下文。
     * 任何异常、无收益或已熔断都走 {@code next.apply(input)} 原样放行，绝不把坏摘要写入
     * 上下文，保证压缩子系统的故障不影响主对话链路（商用级失败语义）。
     *
     * @return 原始或压缩后的事件流；压缩失败时返回未改动 input 对应的流
     */
    @Override
    @SuppressWarnings("PMD.MethodTooLongRule")
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        // 只有 ReActAgent 持有可压缩的 AgentState；其他 Agent 类型无状态可提交，直接放行不干预。
        if (!(agent instanceof ReActAgent reActAgent)) {
            return next.apply(input);
        }
        // ctx 在 SDK 部分调用路径可能为 null，用空上下文兜底。会话 id / 身份都从这里取，
        // 取不到时退化为 "default"/"anonymous"，保证失败计数 key 仍可构造、不因空指针打断主链。
        final RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        final String sessionId = rc.getSessionId() != null ? rc.getSessionId() : "default";
        // userId 是 "tenantId:userId" 复合键（见 HarnessAgentRuntime.streamPrimary），拆出租户段
        // 供失败计数 key 使用；拆不出来时整串当 userId、租户段留空，仍保证会话唯一。
        final String userKey = rc.getUserId() != null ? rc.getUserId() : "anonymous";
        final int sep = userKey.indexOf(':');
        final String tenantId = sep > 0 ? userKey.substring(0, sep) : "";
        final String userId = sep > 0 ? userKey.substring(sep + 1) : userKey;

        // G3 前置：已熔断的会话本轮直接跳过压缩，对话主链照常。
        var check = com.ai.diagnostic.TurnTrace.from(ctx).child("COMPACT", "短期记忆 · 上下文压缩");
        long failures = counter.get(jedis, tenantId, userId, sessionId);
        if (failures >= maxConsecutiveFailures) {
            check.finish("FAILED", "连续失败，熔断期间保留原上下文");
            circuitOpenCounter.increment();
            log.warn("压缩熔断中（连续失败 {} >= {}），跳过本轮压缩：tenant={} user={} session={}",
                    failures, maxConsecutiveFailures, tenantId, userId, sessionId);
            return next.apply(input);
        }

        // 拆分 system 消息：压缩只作用于对话部分（与 SDK CompactionMiddleware 对齐）。
        Msg systemMsg = null;
        List<Msg> conversation;
        List<Msg> messages = input.messages();
        if (messages != null && !messages.isEmpty()
                && messages.get(0).getRole() == io.agentscope.core.message.MsgRole.SYSTEM) {
            systemMsg = messages.get(0);
            conversation = new ArrayList<>(messages.subList(1, messages.size()));
        } else {
            conversation = messages != null ? new ArrayList<>(messages) : new ArrayList<>();
        }
        final Msg sys = systemMsg;
        final int originalTokens = TokenCounterUtil.calculateToken(conversation);

        check.attr("messages", conversation.size()).attr("input", originalTokens);
        MemoryFlushManager flushManager = new MemoryFlushManager(wsManagerRef.get(), compactionModel);
        ConversationCompactor compactor = new ConversationCompactor(compactionModel, flushManager);

        return Flux.defer(() -> compactor
                .compactIfNeeded(rc, conversation, config, agent.getName(), sessionId)
                .contextWrite(c -> c.put(com.ai.diagnostic.TurnTrace.Span.class, check).put("aics.stage", "COMPACTION")
                        .put(com.ai.agent.VersionRecorder.Call.class,
                                check.versionCall("COMPACTION", "model.primary", "memory.compaction")))
                .onErrorResume(error -> {
                    // 压缩调用异常：不提交 + 告警 + 失败计数 +1（不熔断主链）。
                    check.finish("FAILED", "压缩异常，保留原上下文");
                    exceptionCounter.increment();
                    log.warn("压缩调用异常，保留原上下文：session={} err={}",
                            sessionId, error.getMessage());
                    counter.increment(jedis, tenantId, userId, sessionId, failureTtl);
                    return Mono.just(Optional.empty());
                })
                .flatMapMany(opt -> {
                    if (opt.isEmpty()) {
                        check.finish("OK", "未触发压缩，保留原上下文");
                        // 未触发 / 安全 cutoff=0：本轮无压缩，不算失败。
                        return next.apply(input);
                    }
                    List<Msg> compacted = opt.get();

                    // ---- 三道守卫：任一不过则不提交，保留原上下文 ----
                    String reject = guard(originalTokens, compacted);
                    if (reject != null) {
                        check.finish("FAILED", "压缩结果未通过校验，保留原上下文");
                        recordReject(reject);
                        long n = counter.increment(jedis, tenantId, userId, sessionId, failureTtl);
                        log.warn("压缩守卫拒绝提交（保留原上下文）：session={} reason={} "
                                        + "originalTokens={} compactedTokens={} consecutiveFailures={}",
                                sessionId, reject, originalTokens,
                                TokenCounterUtil.calculateToken(compacted), n);
                        return next.apply(input);
                    }

                    // ---- 唯一提交点（复制 SDK applyToContext，SDK 版本是 private） ----
                    AgentState state = RuntimeContext.resolveAgentState(rc, reActAgent);
                    if (state == null) {
                        check.finish("FAILED", "会话状态缺失，未提交压缩");
                        log.warn("压缩守卫：AgentState 为空，跳过提交：session={}", sessionId);
                        return next.apply(input);
                    }
                    List<Msg> ctxList = state.contextMutable();
                    ctxList.clear();
                    ctxList.addAll(compacted);
                    counter.reset(jedis, tenantId, userId, sessionId);
                    check.attr("count", compacted.size()).finish("OK", "已更新压缩上下文");
                    submittedCounter.increment();
                    log.info("压缩守卫通过并提交：session={} originalTokens={} compactedTokens={} "
                                    + "msgs={}->{}",
                            sessionId, originalTokens, TokenCounterUtil.calculateToken(compacted),
                            conversation.size(), compacted.size());

                    List<Msg> newMessages = new ArrayList<>();
                    if (sys != null) {
                        newMessages.add(sys);
                    }
                    newMessages.addAll(compacted);
                    return next.apply(new ReasoningInput(newMessages, input.tools(), input.options()));
                }));
    }

    /**
     * 三道守卫。全部通过返回 {@code null}；否则返回拒绝原因（用于日志与指标）。
     *
     * <p>包级可见（非 private）供同包单元测试直接喂入占位串/空摘要/无收益输入验证拒绝语义，
     * 测试不改生产行为；生产仅由 {@link #onReasoning} 调用。
     */
    String guard(int originalTokens, List<Msg> compacted) {
        // G1：找到摘要消息，正文非空且非 SDK 占位串。
        Msg summaryMsg = null;
        for (Msg m : compacted) {
            if (ConversationCompactor.SUMMARY_MSG_NAME.equals(m.getName())) {
                summaryMsg = m;
                break;
            }
        }
        if (summaryMsg == null) {
            return "no_summary_message";
        }
        String summaryText = summaryMsg.getTextContent() == null ? "" : summaryMsg.getTextContent().strip();
        if (summaryText.isEmpty()) {
            return "empty_summary";
        }
        if (summaryText.contains(PLACEHOLDER_SUMMARY_UNAVAILABLE)
                || summaryText.contains(PLACEHOLDER_SUMMARY_FAILED_PREFIX)) {
            return "placeholder_summary";
        }

        // G2：压缩后必须确实收缩（压后 < 原 × (1 - minShrinkRatio)）。
        int compactedTokens = TokenCounterUtil.calculateToken(compacted);
        int minAllowed = (int) Math.ceil(originalTokens * (1.0 - minShrinkRatio));
        if (compactedTokens >= minAllowed) {
            return "no_shrink";
        }

        // G3 已在 onReasoning 入口前置检查（failures < max），此处不重复。
        return null;
    }
}
