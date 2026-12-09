package com.ai.agent;

import com.ai.agent.intent.IntentCategory;
import com.ai.agent.intent.IntentResult;
import com.ai.agent.intent.SlotExtractor;
import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 混合意图编排器（R3 tasks 5.1~5.5，design §6）：多标签轮次由应用代码并行调用
 * 多个 Agent——每个非 GENERAL 标签路由到对应领域 Agent，GENERAL 标签作为并行子任务
 * 交给主 Agent。
 *
 * <p><b>决策在代码里（spec「混合意图并行编排」）</b>：拆成几个分支、派给谁、各等多久、
 * 怎么合并全部确定可控，不交给模型临场 spawn——模型无派活权（Agent 一律
 * disableSubagents），任务分发只在应用层。
 *
 * <p><b>失败隔离</b>：每个分支有独立超时（{@code subtask-timeout-seconds}，默认 15s），
 * 单个超时/异常只把该分支降级成固定话术，其余分支照常返回，绝不拖垮整轮
 * （spec「分支独立超时」「单分支失败降级不拖累其他分支」）。
 *
 * <p><b>槽位门按分支拦截（design §4.6，tasks 5.3）</b>：缺订单号时只拦
 * requiresOrderNo 的分支（该分支回前置澄清话术，不启动该分支 Agent、不调工具），
 * 不需要订单号的分支照常执行——与单标签整轮拦截（IntentOrchestrationService.decideRoute）
 * 同一套判据（isListIntent 正向放行 + hasPlausibleIdToken fail-open），单一口径。
 *
 * <p><b>确定性汇总（spec）</b>：按标签顺序用模板拼接，不额外发起 LLM 润色——
 * 可复现、可回归、不引入新的幻觉面。
 *
 * <p><b>资源上限（spec「分支数超上限截断」）</b>：{@code max-subtasks}（默认 3）限制
 * 单轮并行分支数，超出截断并在诊断记录，防止一句话无限放大 token/QPS。
 *
 * <p><b>多实例语义（spec「多实例语义」）</b>：编排器不持有跨请求状态——分支生命周期
 * 在轮次请求内完成（per-turn 虚拟线程 + 并发结构随轮次生灭），无全局资源竞争，
 * 双实例部署下混合轮次行为与单实例一致。
 *
 * <p><b>执行体注入（决策/执行分离）</b>：本类不依赖 HarnessAgentRuntime——分支执行
 * 通过 {@link SubtaskExecutor} 函数接口注入（链路层用 streamDomain / streamPrimary
 * 实现），保持编排器可单测、执行体可流式。
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class MixedIntentOrchestrator {

    /** 分支降级话术：超时/异常分支的汇总贡献（固定文案，可回归）。 */
    static final String DEGRADED_TEXT = "该问题暂时未查到结果，请稍后重试或联系人工客服。";

    /** 分支截断提示：超上限轮次的汇总尾部提示。 */
    static final String TRUNCATED_TEXT = "本轮先处理了上述几项，如还有其他事项请继续提问。";

    /** 分支失败码：订单号槽位门拦截（statusOf 归类为 gated）。 */
    private static final String FAILURE_ORDER_SLOT_GATE = "order_slot_gate";

    /** 分支失败码：分支返回空答案（statusOf 归类为 empty）。 */
    private static final String FAILURE_EMPTY_ANSWER = "empty_answer";

    /** 分支失败码前缀：超时类失败（interrupted-by-timeout / timeout-swallowed 等）。 */
    private static final String FAILURE_PREFIX_TIMEOUT = "timeout";

    /** 标签 → 分支显示名（混合意图汇总用）：GENERAL 为保留标签，其余为当前已配置的业务标签。 */
    private static final java.util.Map<String, String> TAG_LABELS = java.util.Map.of(
            "ORDER", "订单查询",
            "LOGISTICS", "物流查询",
            "TICKET", "工单服务",
            "GEO", "城市信息",
            "WEATHER", "天气查询",
            IntentCategory.GENERAL.name(), "其他问题");

    /** 平台配置（max-subtasks / subtask-timeout-seconds / 澄清话术模板）。 */
    private final AiCsProperties properties;

    /** 槽位抽取器（按分支拦截的列表意图与 fail-open 判定，与单标签门同一套）。 */
    private final SlotExtractor slotExtractor;

    /** 指标注册器（aics_orchestration_branch_total{tag,status}）。 */
    private final MeterRegistry meterRegistry;

    /**
     * 虚拟线程池：分支几乎全是模型/MCP IO（秒级阻塞），虚拟线程比占用有界平台线程合适
     * （JDK21）；每分支一个，随轮次生灭。
     */
    @SuppressWarnings("PMD.ThreadPoolCreationRule")
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * 构造注入（无 @PostConstruct——无启动期初始化，纯运行期编排）。
     *
     * @param properties     平台配置
     * @param slotExtractor  槽位抽取器（按分支门判据）
     * @param meterRegistry  指标注册器
     */
    public MixedIntentOrchestrator(AiCsProperties properties, SlotExtractor slotExtractor,
                                   MeterRegistry meterRegistry) {
        this.properties = properties;
        this.slotExtractor = slotExtractor;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 单个分支的执行结果（tasks 5.5 subtask_finished 事件与 SUBTASK 诊断的载荷）。
     *
     * <p><b>时间口径（spec observability-baseline「并行阶段时间口径」）</b>：除相对耗时
     * {@code elapsedMs} 外，新增墙钟绝对起止 {@code startMs/endMs}（同一时基
     * {@link System#currentTimeMillis()}）。只有绝对时间戳才能在收口时把并行分支投影到
     * 同一时间轴算区间并集——单独的 elapsedMs 无起点信息，无法判断分支是否重叠。
     *
     * @param tag       分支标签（ORDER/TICKET/.../GENERAL）
     * @param succeeded 分支是否成功（gate 澄清分支=false，不启动 Agent）
     * @param answer    分支答复（成功=Agent 输出；门拦截=澄清话术；降级=空串）
     * @param elapsedMs 分支相对耗时（毫秒；降级超时分支为 0）
     * @param failure   失败原因（成功分支为 null；timeout_15s / empty_answer / 异常摘要）
     * @param startMs   分支开始墙钟时刻（毫秒 epoch；兼容构造缺省为 0）
     * @param endMs     分支结束墙钟时刻（毫秒 epoch；兼容构造缺省为 0）
     */
    public record SubtaskOutcome(String tag, boolean succeeded, String answer,
                                 long elapsedMs, String failure,
                                 long startMs, long endMs) {

        /**
         * 五参兼容构造：老调用点（纯逻辑测试、外部观察者）不传绝对时间时，起止缺省 0。
         *
         * <p>起止为 0 的 outcome 在 {@link IntervalUnion#of} 中因 end&lt;=start 被过滤，
         * 不参与墙钟并集/累计计算——老测试只断言状态与汇总语义，不受时间口径影响。
         *
         * @param tag       分支标签
         * @param succeeded 是否成功
         * @param answer    答复
         * @param elapsedMs 相对耗时
         * @param failure   失败原因
         */
        public SubtaskOutcome(String tag, boolean succeeded, String answer,
                              long elapsedMs, String failure) {
            this(tag, succeeded, answer, elapsedMs, failure, 0L, 0L);
        }
    }

    /**
     * 分支结果的五态口径（success/gated/empty/error/timeout）——诊断节点、事件载荷
     * 与 {@code aics_orchestration_branch_total{tag,status}} 指标共用同一映射，
     * 单一事实源防止三处漂移。
     *
     * @param o 分支结果
     * @return 五态标识
     */
    public static String statusOf(SubtaskOutcome o) {
        if (o.succeeded()) {
            return "success";
        }
        if (FAILURE_ORDER_SLOT_GATE.equals(o.failure())) {
            return "gated";
        }
        if (FAILURE_EMPTY_ANSWER.equals(o.failure())) {
            return "empty";
        }
        if (o.failure() != null && o.failure().startsWith(FAILURE_PREFIX_TIMEOUT)) {
            return "timeout";
        }
        return "error";
    }

    /**
     * 混合轮单分支的诊断/事件记录载体（链路层落 SUBTASK 节点与 subtask 事件的输入）。
     *
     * <p>工具节点由分支执行体（streamAgent toolSink）交链路层挂 SUBTASK 下——编排器
     * 不直接依赖 DiagnosticRecorder（保持可单测），诊断写入由链路层在 join 汇合后
     * 串行收口（detail_json 读-合并-写非原子，分支线程并发写会互相覆盖）。
     *
     * @param tag       分支标签
     * @param status    分支状态（statusOf 五态）
     * @param elapsedMs 分支耗时（毫秒）
     * @param answer    分支答复（成功=Agent 输出；门拦截=澄清话术；降级=空串）
     * @param failure    失败原因（成功分支为 null）
     * @param tools     该分支工具节点列表（streamAgent 采集；无工具调用为 null）
     */
    public record BranchRecord(String tag, String status, long elapsedMs,
                               String answer, String failure,
                               java.util.List<java.util.Map<String, Object>> tools) {
    }

    /**
     * 混合轮汇总结果（outcomes 与输入标签同序，便于按顺序落事件与拼接答复）。
     *
     * <p><b>时间口径</b>：{@code wallClockMs} 是各分支墙钟区间的并集（用户实际等待、
     * 写 {@code total_ms}），{@code cumulativeMs} 是各分支区间长度之和（总计算量、写
     * detail_json）。两者在 {@link #orchestrate} join 汇合后由 {@link IntervalUnion} 统一计算。
     *
     * @param answer       汇总答复（模板拼接，无 LLM 润色）
     * @param outcomes     分支结果列表（含被门拦截的分支）
     * @param succeeded    成功分支数
     * @param failed       失败分支数（含门拦截与降级）
     * @param truncated    是否发生分支截断
     * @param wallClockMs  分支墙钟区间并集（毫秒）
     * @param cumulativeMs 分支区间累计和（毫秒）
     */
    public record MergeResult(String answer, List<SubtaskOutcome> outcomes,
                              int succeeded, int failed, boolean truncated,
                              long wallClockMs, long cumulativeMs) {

        /**
         * 五参兼容构造：老调用点不传时间口径时缺省 0（老测试不断言时间字段）。
         *
         * @param answer    汇总答复
         * @param outcomes  分支结果列表
         * @param succeeded 成功分支数
         * @param failed    失败分支数
         * @param truncated 是否截断
         */
        public MergeResult(String answer, List<SubtaskOutcome> outcomes,
                           int succeeded, int failed, boolean truncated) {
            this(answer, outcomes, succeeded, failed, truncated, 0L, 0L);
        }

        /**
         * 是否全部分支失败（整轮仍成功收口——汇总文本是降级话术集合）。
         *
         * @return true 表示没有任何分支成功
         */
        public boolean allFailed() {
            return succeeded == 0;
        }
    }

    /**
     * 分支执行体（链路层注入）：按标签返回该分支的完整答复。
     *
     * <p>实现方用 DomainAgentRegistry.byTag（非 GENERAL）或主 Agent（GENERAL）执行；
     * 编排器负责超时、降级、指标与汇总，执行方只管跑完。
     */
    @FunctionalInterface
    public interface SubtaskExecutor {

        /**
         * 执行单个分支。
         *
         * @param tag 分支标签
         * @return 该分支完整答复
         * @throws Exception 执行异常（由编排器降级为固定话术）
         */
        String execute(String tag) throws Exception;
    }

    /**
     * 并行执行全部分支并返回汇总（tasks 5.1 判据入口）。
     *
     * <p>本方法不抛异常：任一分支的失败（超时/异常/空答复）都被转换为降级结果，
     * 整轮永不因分支失败而失败（spec「单分支失败降级不拖累其他分支」）。
     *
     * <p>分支构成（design §3）：全部标签（含 GENERAL）各起一个分支——GENERAL 分支
     * 由链路层执行体交给主 Agent；超上限截断取前 N 个（标签顺序 = 意图结果顺序）。
     * 槽位门在分支启动前判定（gate 命中的分支不调 executor，直接以澄清话术参与汇总）。
     *
     * @param intent   意图结果（标签 + 订单号槽位）
     * @param message  守卫后的用户消息（列表意图与 fail-open 判定）
     * @param executor 分支执行体（链路层注入）
     * @param observer 分支事件观察者（started/finished/gate 落库回调，链路层实现；
     *                 编排器不直接依赖 TurnEventPublisher/DiagnosticRecorder——
     *                 事件与诊断的写入时机由链路层收口，测试可注入 no-op）
     * @return 汇总结果（永不 null）
     */
    public MergeResult orchestrate(IntentResult intent, String message,
                                   SubtaskExecutor executor, SubtaskObserver observer) {
        AiCsProperties.Agent.MultiAgent cfg = properties.getAgent().getMultiAgent();
        int max = Math.max(1, cfg.getMaxSubtasks() == null ? 3 : cfg.getMaxSubtasks());
        long timeoutSeconds = Math.max(1L, cfg.getSubtaskTimeoutSeconds() == null
                ? 15 : cfg.getSubtaskTimeoutSeconds());

        // 分支上限截断（spec「分支数超上限截断」）：标签顺序取前 N，截断事实进诊断
        List<String> tags = intent.tags();
        boolean truncated = tags.size() > max;
        List<String> selected = tags.subList(0, Math.min(tags.size(), max));

        List<CompletableFuture<SubtaskOutcome>> futures = selected.stream()
                .map(tag -> {
                    // 派发墙钟时刻：降级分支（超时触发）拿不到 executeBranch 内部的 start，
                    // 用它作区间起点，使降级分支占用的整段等待墙钟也计入并集
                    long dispatchStart = System.currentTimeMillis();
                    return CompletableFuture
                            .supplyAsync(() -> executeBranch(tag, intent, message, executor, observer), workers)
                            // 分支独立超时（spec「分支独立超时」）：执行体内部超时是第一道防线，
                            // orTimeout 是第二道——防执行体卡在非阻塞路径让整轮无限等待；
                            // +2s 余量给执行体自身的超时留优先触发机会（谁先到算谁的）
                            .orTimeout(timeoutSeconds + 2L, TimeUnit.SECONDS)
                            .exceptionally(err -> degraded(tag, err, timeoutSeconds, observer, dispatchStart));
                })
                .toList();

        // join 汇合：所有分支都已完成或降级（futures 内部已吞异常，join 不会抛）
        List<SubtaskOutcome> outcomes = futures.stream().map(CompletableFuture::join).toList();
        int succeeded = (int) outcomes.stream().filter(SubtaskOutcome::succeeded).count();

        // 时间口径（spec 并行阶段）：把各分支的墙钟绝对区间投影到同一时间轴算并集。
        // 只有并行分支才可能出现重叠——单分支时并集==累计==该分支区间长度，口径自洽。
        List<long[]> intervals = outcomes.stream()
                .map(o -> new long[]{o.startMs(), o.endMs()})
                .toList();
        IntervalUnion.Timing timing = IntervalUnion.of(intervals);

        MergeResult result = new MergeResult(merge(outcomes, truncated), outcomes,
                succeeded, outcomes.size() - succeeded, truncated,
                timing.wallClockMs(), timing.cumulativeMs());
        log.info("混合轮编排完成：tags={} 分支成功 {}/{} 截断={} 汇总 {} 字 墙钟={}ms 累计={}ms",
                selected, succeeded, outcomes.size(), truncated, result.answer().length(),
                timing.wallClockMs(), timing.cumulativeMs());
        return result;
    }

    /**
     * 分支事件观察者（链路层实现 subtask_started/subtask_finished 事件落库与
     * SUBTASK 诊断节点）。
     */
    public interface SubtaskObserver {

        /**
         * 分支启动通知（gate 分支也通知——澄清也是该分支的"结果"）。
         *
         * @param tag 分支标签
         */
        void onStart(String tag);

        /**
         * 分支结束通知（成功/失败/门拦截/降级统一走这里）。
         *
         * @param outcome 分支结果
         */
        void onFinish(SubtaskOutcome outcome);
    }

    /**
     * 执行单个分支：槽位门判定 →（拦截）澄清话术 / （放行）执行体调用。
     *
     * @param tag      分支标签
     * @param intent    意图结果（订单号槽位）
     * @param message   用户消息（门判据）
     * @param executor  执行体
     * @param observer  事件观察者
     * @return 分支结果（永不 null；不抛异常）
     */
    private SubtaskOutcome executeBranch(String tag, IntentResult intent, String message,
                                         SubtaskExecutor executor, SubtaskObserver observer) {
        long start = System.currentTimeMillis();
        observer.onStart(tag);
        try {
            // 槽位门按分支拦截（design §4.6 / tasks 5.3）：与单标签门同一套判据——
            // requiresOrderNo + 缺号 + 非列表意图；fail-open 分层只在句中有疑似 ID 时放行。
            // 门只拦本分支（澄清话术参与汇总），其他分支不受影响。
            if (requiresOrderNo(tag) && !intent.hasOrderNo()
                    && !slotExtractor.isListIntent(message)
                    && !slotExtractor.hasPlausibleIdToken(message)) {
                // 墙钟起止：门拦截分支同样占用了从派发到判定的时间片，必须记录，
                // 否则并集会漏算这段——虽然极短，但口径必须完整（spec 并行阶段时间口径）
                long gatedEnd = System.currentTimeMillis();
                SubtaskOutcome gated = new SubtaskOutcome(tag, false,
                        clarifyTextFor(tag), elapsed(start), "order_slot_gate", start, gatedEnd);
                observer.onFinish(gated);
                recordBranchMetric(gated);
                log.info("混合轮分支槽位门拦截：tag={} 不启动该分支 Agent", tag);
                return gated;
            }

            String answer = executor.execute(tag);
            if (answer == null || answer.isBlank()) {
                // 空答复是失败形态（模型输出空但未抛异常）：按降级参与汇总，不冒充成功
                long emptyEnd = System.currentTimeMillis();
                SubtaskOutcome empty = new SubtaskOutcome(tag, false, "", elapsed(start),
                        "empty_answer", start, emptyEnd);
                observer.onFinish(empty);
                recordBranchMetric(empty);
                return empty;
            }
            long okEnd = System.currentTimeMillis();
            SubtaskOutcome ok = new SubtaskOutcome(tag, true, answer.strip(), elapsed(start),
                    null, start, okEnd);
            observer.onFinish(ok);
            recordBranchMetric(ok);
            return ok;
        } catch (Exception e) {
            log.warn("混合轮分支执行失败：tag={} err={}", tag, e.toString());
            long failEnd = System.currentTimeMillis();
            SubtaskOutcome failed = new SubtaskOutcome(tag, false, "", elapsed(start),
                    safeMessage(e), start, failEnd);
            observer.onFinish(failed);
            recordBranchMetric(failed);
            return failed;
        }
    }

    /**
     * 超时/未捕获异常分支的降级（第二道防线 orTimeout 触发或执行体抛出）。
     *
     * @param tag           分支标签
     * @param err           异常（CompletionException 穿透取 cause）
     * @param timeoutSeconds 超时预算（秒）
     * @param observer      事件观察者
     * @param startMs       分支派发墙钟时刻（区间起点，超时分支占用整段等待时间）
     * @return 降级分支结果
     */
    private SubtaskOutcome degraded(String tag, Throwable err, long timeoutSeconds,
                                    SubtaskObserver observer, long startMs) {
        Throwable cause = err instanceof CompletionException && err.getCause() != null
                ? err.getCause() : err;
        boolean timeout = cause instanceof TimeoutException;
        String failure = timeout ? "timeout_" + timeoutSeconds + "s" : safeMessage(cause);
        log.warn("混合轮分支降级：tag={} reason={}", tag, failure);
        // elapsedMs 维持历史语义 0（demo 分支"无有效产出"），但墙钟起止必须记录：
        // 超时分支实际上占满了整段等待窗口，不记会让并集少算这段时间而虚低
        long degradeEnd = System.currentTimeMillis();
        SubtaskOutcome degraded = new SubtaskOutcome(tag, false, "", 0L, failure, startMs, degradeEnd);
        observer.onFinish(degraded);
        recordBranchMetric(degraded);
        return degraded;
    }

    /**
     * 汇总：按分支顺序模板拼接（标签头 + 答复），无 LLM 润色（spec「汇总」）。
     *
     * <p>槽位门拦截分支的答复是澄清话术（succeeded=false 但 answer 非空）——
     * 澄清也是该分支对用户的"回答"，直接展示而非换成降级话术。
     *
     * @param outcomes  分支结果列表（与标签同序）
     * @param truncated 是否发生截断
     * @return 汇总答复
     */
    private String merge(List<SubtaskOutcome> outcomes, boolean truncated) {
        StringJoiner joiner = new StringJoiner("\n\n");
        for (SubtaskOutcome outcome : outcomes) {
            // 分支头格式：【标签中文域】——GENERAL 显示为「其他问题」（labelFor 单一事实源）
            String label = labelFor(outcome.tag());
            joiner.add("【" + label + "】\n" + (outcome.answer() == null || outcome.answer().isBlank()
                    ? DEGRADED_TEXT : outcome.answer()));
        }
        if (truncated) {
            joiner.add(TRUNCATED_TEXT);
        }
        return joiner.toString();
    }

    /**
     * 标签的中文域标签（汇总显示 + subtask 事件 payload 用；未配置映射的标签用原名）。
     *
     * <p>公开静态：链路层 observer 构造 subtask_started/finished 事件载荷需要同一份
     * 标签中文名，单一事实源避免两处漂移。
     *
     * @param tag 标签
     * @return 中文标签（GENERAL=其他问题）
     */
    public static String labelFor(String tag) {
        String label = TAG_LABELS.get(tag);
        // 未配置的业务标签原样返回（标签由配置定义，代码不穷举）
        return label != null ? label : tag;
    }

    /**
     * 标签是否需要订单号槽位（与单标签门同一口径，design §4.6）。
     *
     * @param tag 分支标签
     * @return true 表示该分支执行需要订单号
     */
    private boolean requiresOrderNo(String tag) {
        return "ORDER".equals(tag) || "LOGISTICS".equals(tag);
    }

    /**
     * 缺号澄清话术（按分支标签构造，与单标签门同一模板）。
     *
     * @param tag 分支标签
     * @return 澄清话术
     */
    private String clarifyTextFor(String tag) {
        String template = properties.getAgent().getIntent().getOrderClarifyText();
        String domainLabel = "LOGISTICS".equals(tag) ? "物流进度" : "订单详情";
        return template.replace("{tag}", domainLabel);
    }

    /**
     * 分支指标计数（tasks 5.2 判据：aics_orchestration_branch_total{tag,status}）。
     *
     * @param o 分支结果（status 由 {@link #statusOf} 统一映射）
     */
    private void recordBranchMetric(SubtaskOutcome o) {
        try {
            Counter.builder("aics_orchestration_branch_total")
                    .tag("tag", o.tag())
                    .tag("status", statusOf(o))
                    .register(meterRegistry)
                    .increment();
        } catch (Exception e) {
            // 指标是观测数据：失败只记日志，不影响编排
            log.warn("分支指标记录失败（不影响编排）：{}", e.getClass().getSimpleName());
        }
    }

    /**
     * 分支耗时（毫秒）。
     *
     * @param start 开始时刻
     * @return 耗时
     */
    private long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }

    /**
     * 异常安全摘要（截断 120 字符，不落完整堆栈到分支结果）。
     *
     * @param e 异常
     * @return 安全摘要
     */
    private String safeMessage(Throwable e) {
        String msg = e.getClass().getSimpleName();
        return msg.length() > 120 ? msg.substring(0, 120) : msg;
    }

    /**
     * 停机清理虚拟线程池。
     */
    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
