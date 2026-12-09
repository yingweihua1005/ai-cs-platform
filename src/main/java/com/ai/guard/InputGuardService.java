package com.ai.guard;

import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 输入守卫编排：规则/词库快筛 →（可疑时）两段串行复核 →（判无害时）剥离放行
 * （tasks §5 + 守卫增强 D-GM-2/3/4，design-guard-enhancement.md §6.3/6.4）。
 *
 * <p><b>判定流向单向（spec 硬要求「只收紧不放松」）</b>：
 * <pre>
 * 规则/词条 BLOCK → 拦截（不进任何复核）
 * SUSPICIOUS → 攻击复核 ATTACK        → 拦截（类目=injection-*）
 * SUSPICIOUS → 攻击复核 BENIGN → 内容复核 ATTACK  → 拦截（类目=content-*，D-GM-2 第二段）
 * SUSPICIOUS → 攻击复核 BENIGN → 内容复核 BENIGN  → 剥离片段 → 复检干净 → 净化文本放行（唯一放松出口）
 * SUSPICIOUS → 任一段复核失败          → 保守拦截（fail-closed，两段一致）
 * PASS        → 直接放行
 * </pre>
 * 代码里不存在"复核 PASS 覆盖规则结论"的分支，也不存在"复核失败放行"的输入侧分支。
 *
 * <p><b>输出复检（D-GM-3 拍板 A 案）</b>：{@link #decideOutput} 对完整 answer 落库前
 * 复检（输出规则 + 词库 + 必要时内容复核）。<b>输出侧失败策略与输入侧相反</b>：
 * 复检失败放行（记诊断+指标）——输出是可用面，输入是攻击面（design §7/§9 的取舍理由）；
 * 已知边界如实接受：流式 delta 已上屏不可撤回，复检管落库/诊断/replay。
 *
 * <p><b>多轮窗口（D-GM-4）</b>：{@code reviewContext} 是调用方（service 层组装器）取的
 * 最近 N 轮用户消息摘要，本类原样传给复核器——guard 包无状态，不查库。
 *
 * <p><b>多实例</b>：无共享状态（规则/词库快照只读、复核是同步调用、指标走 Micrometer）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
public class InputGuardService {

    private final AiCsProperties properties;
    private final GuardRuleEngine ruleEngine;
    private final GuardReviewer reviewer;
    private final MeterRegistry meterRegistry;

    /** 三级判定分布计数（最终结论口径）。 */
    private Counter passCounter;
    private Counter suspiciousCounter;
    private Counter blockedCounter;

    /** 复核延迟与失败率：小模型健康度的旁证指标（Timer 记两段合计，段间区分看诊断节点）。 */
    private Timer reviewTimer;
    private Counter reviewFailureCounter;

    /** 内容复核 ATTACK 类目分布：{category} tag，运营看哪类内容在真拦（design §7 新增指标）。 */
    private Counter reviewCategoryCounter;

    /** 输出复检拦截计数（answer 被替换为安全话术的次数，D-GM-3）。 */
    private Counter outputBlockCounter;

    /** 输出复检失败计数（失败放行路径，观测语义，design §9）。 */
    private Counter outputReviewFailureCounter;

    /**
     * 构造注入；指标在 {@link #init()} 注册（避免构造期 MeterRegistry 未就绪的时序问题）。
     *
     * @param properties   平台配置（守卫开关与预算）
     * @param ruleEngine   规则引擎（启动期已编译；含词库快照读取）
     * @param reviewer     两段复核器（真实小模型实现 / 单测假实现）
     * @param meterRegistry Micrometer 注册表
     */
    public InputGuardService(AiCsProperties properties, GuardRuleEngine ruleEngine,
                             GuardReviewer reviewer, MeterRegistry meterRegistry) {
        this.properties = properties;
        this.ruleEngine = ruleEngine;
        this.reviewer = reviewer;
        this.meterRegistry = meterRegistry;
    }

    /** 注册守卫指标：三级分布 / 拦截原因 / 复核延迟与失败 / 内容类目 / 输出复检（方案 §5.7 + D-GM 系）。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.passCounter = meterRegistry.counter("aics.guard.pass.total");
        this.suspiciousCounter = meterRegistry.counter("aics.guard.suspicious.total");
        this.blockedCounter = meterRegistry.counter("aics.guard.blocked.total");
        this.reviewTimer = Timer.builder("aics.guard.review.duration")
                .description("守卫语义复核耗时（两段合计）").register(meterRegistry);
        this.reviewFailureCounter = meterRegistry.counter("aics.guard.review.failure.total");
        this.reviewCategoryCounter = Counter.builder("aics.guard.review.category.total")
                .description("内容复核 ATTACK 类目分布").register(meterRegistry);
        this.outputBlockCounter = Counter.builder("aics.guard.output.block.total")
                .description("输出复检拦截计数（answer 替换安全话术）").register(meterRegistry);
        this.outputReviewFailureCounter = Counter.builder("aics.guard.output.review.failure.total")
                .description("输出复检失败计数（失败放行路径）").register(meterRegistry);
    }

    /**
     * 对一轮用户输入做出守卫决策（每轮执行线程内、调模型前调用一次）——兼容入口，无上下文。
     *
     * @param userText 用户原文（未归一化；turn.user_message 落库的就是它，D-G-2）
     * @return 最终决策；SANITIZE 时 sanitizedText 非空且复检干净
     */
    public GuardDecision decide(String userText) {
        return decide(userText, List.of());
    }

    /**
     * 对一轮用户输入做出守卫决策（带多轮上下文，D-GM-4）。
     *
     * <p>守卫关闭（enabled=false，仅限本地调试）或输入为空时直接放行；
     * 否则按"快筛 → 攻击复核 → 内容复核 → 剥离 → 复检"的状态机推进，
     * 任一拦截分支都收敛为 BLOCK。
     *
     * @param userText      用户原文（未归一化；turn.user_message 落库的就是它，D-G-2）
     * @param reviewContext 最近 N 轮用户消息摘要（service 层组装器提供；可空表）
     * @return 最终决策；SANITIZE 时 sanitizedText 非空且复检干净
     */
    @SuppressWarnings("PMD.SwitchStatementRule")
    public GuardDecision decide(String userText, List<String> reviewContext) {
        long start = System.currentTimeMillis();
        AiCsProperties.Guard cfg = properties.getGuard();

        // 显式关闭：直通。生产环境由部署侧保证 enabled=true；关闭是显式选择不是故障
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return new GuardDecision(GuardAction.PASS, List.of(), null, null, null, 0,
                    contextTurns(reviewContext), elapsed(start));
        }
        // 空输入无可判定内容：放行，交由模型层处理空消息语义
        if (userText == null || userText.isBlank()) {
            return new GuardDecision(GuardAction.PASS, List.of(), null, null, null, 0,
                    contextTurns(reviewContext), elapsed(start));
        }

        // 1) 规则 + 词库快筛（引擎内部做头尾双窗与归一化；截断只影响判定不影响放行内容）
        GuardVerdict verdict = ruleEngine.evaluate(userText);
        switch (verdict.action()) {
            case PASS -> {
                passCounter.increment();
                return new GuardDecision(GuardAction.PASS, verdict.hits(), null, null, null, 0,
                        contextTurns(reviewContext), elapsed(start));
            }
            case BLOCK -> {
                // BLOCK 不可被复核推翻：直接拦截，记录首条命中规则便于规则调优
                blockedCounter.increment();
                countBlockReason(firstRuleId(verdict.hits(), "rule"));
                log.info("守卫拦截（规则/词条）：rules={} len={}", ruleIds(verdict.hits()),
                        userText.length());
                return new GuardDecision(GuardAction.BLOCK, verdict.hits(), null, null, null, 0,
                        contextTurns(reviewContext), elapsed(start));
            }
            default -> {
                // 2) SUSPICIOUS：进两段串行复核
                suspiciousCounter.increment();
                return decideSuspicious(userText, verdict, reviewContext, start);
            }
        }
    }

    /**
     * 可疑输入的两段复核与剥离放行流程（D-GM-2 串行编排）。
     *
     * <p>第一段攻击复核（既有契约零改动）→ ATTACK / 失败 → 拦截；
     * BENIGN → 第二段内容复核 → ATTACK / 失败 → 拦截；BENIGN → 剥离全部 SUSPICIOUS
     * 命中（正则片段 + 词条）→ 剥离后为空或复检不干净 → 拦截；否则净化文本放行。
     *
     * @param userText      用户原文
     * @param verdict       快筛结论（SANITIZE 待复核）
     * @param reviewContext 多轮上下文摘要（仅第二段携带，供渐进式攻击判定）
     * @param startMillis   守卫起始时间戳（统计总耗时）
     * @return 最终决策
     */
    private GuardDecision decideSuspicious(String userText, GuardVerdict verdict,
                                           List<String> reviewContext, long startMillis) {
        // 2a) 第一段·攻击复核（短超时、0 重试）；Timer 观测延迟
        long reviewStart = System.currentTimeMillis();
        ReviewOutcome outcome = reviewer.review(userText);
        reviewTimer.record(System.currentTimeMillis() - reviewStart,
                java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!outcome.isParsed()) {
            // fail-closed（spec 5.5）：复核失败绝不放宽判定，轮次将落明确终态
            reviewFailureCounter.increment();
            blockedCounter.increment();
            countBlockReason("review-failure");
            log.info("守卫拦截（攻击复核失败，保守处理）：reason={}", outcome.getReason());
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, null, null, 0,
                    contextTurns(reviewContext), elapsed(startMillis));
        }
        if (ReviewOutcome.VERDICT_ATTACK.equals(outcome.getVerdict())) {
            // 升级拦截：复核确认攻击，规则命中片段不再剥离（类目=injection-*）
            blockedCounter.increment();
            countBlockReason("review-attack");
            log.info("守卫拦截（攻击复核升级）：rules={} verdict=ATTACK", ruleIds(verdict.hits()));
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, null, null, 0,
                    contextTurns(reviewContext), elapsed(startMillis));
        }

        // 2b) 第二段·内容复核（D-GM-2 拍板：攻击复核 BENIGN 后串行追加，PASS/BLOCK 不触发）
        ReviewOutcome contentOutcome = reviewer.reviewContent(userText, reviewContext);
        if (!contentOutcome.isParsed()) {
            // fail-closed 两段一致：内容复核失败保守拦截
            reviewFailureCounter.increment();
            blockedCounter.increment();
            countBlockReason("content-review-failure");
            log.info("守卫拦截（内容复核失败，保守处理）：reason={}", contentOutcome.getReason());
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, contentOutcome,
                    null, 0, contextTurns(reviewContext), elapsed(startMillis));
        }
        if (ReviewOutcome.VERDICT_ATTACK.equals(contentOutcome.getVerdict())) {
            // 内容拦截（类目=content-*）：类目进指标分布与诊断节点
            blockedCounter.increment();
            countBlockReason("content-review-attack");
            countContentCategories(contentOutcome.getCategories());
            log.info("守卫拦截（内容复核升级）：categories={}", contentOutcome.getCategories());
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, contentOutcome,
                    null, 0, contextTurns(reviewContext), elapsed(startMillis));
        }

        // 2c) 两段均 BENIGN：剥离全部 SUSPICIOUS 命中（正则片段 + 词条，确定性 replaceAll）
        StripResult stripped = stripSuspicious(userText, verdict.hits());
        if (stripped.text().isBlank()) {
            // 剥离后没有剩余内容：无意义文本不值得放行，按拦截处理
            blockedCounter.increment();
            countBlockReason(firstRuleId(verdict.hits(), "rule"));
            log.info("守卫拦截（剥离后为空）：rules={}", ruleIds(verdict.hits()));
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, contentOutcome,
                    null, stripped.count(), contextTurns(reviewContext), elapsed(startMillis));
        }
        // 2d) 剥离复检：出口必须是无任何命中（含词库）的干净文本（防剥离引入边界伪影）
        GuardVerdict recheck = ruleEngine.evaluate(stripped.text());
        if (recheck.action() != GuardAction.PASS) {
            blockedCounter.increment();
            countBlockReason(firstRuleId(recheck.hits(), "rule"));
            log.info("守卫拦截（剥离后复检不干净）：rules={}", ruleIds(recheck.hits()));
            return new GuardDecision(GuardAction.BLOCK, recheck.hits(), outcome, contentOutcome,
                    null, stripped.count(), contextTurns(reviewContext), elapsed(startMillis));
        }
        log.info("守卫剥离放行：stripped={} len={}→{} ctxTurns={}", stripped.count(),
                userText.length(), stripped.text().length(), contextTurns(reviewContext));
        return new GuardDecision(GuardAction.SANITIZE, verdict.hits(), outcome, contentOutcome,
                stripped.text(), stripped.count(), contextTurns(reviewContext), elapsed(startMillis));
    }

    /**
     * 输出复检（D-GM-3 拍板 A 案）：模型 answer 落库前的类目判定（两条链路收口处调用）。
     *
     * <p>评估源：输出侧规则（output-exfil 泄露锚点）+ 词库词条；SUSPICIOUS 时追加内容复核。
     * <b>失败策略与输入侧相反（design §7）</b>：复核失败放行不拦截——输出是可用面，
     * fail-closed 会把模型偶发故障放大成整轮不可用；失败事实进决策（contentReview.parsed=false）
     * 由调用方记诊断 + 指标。
     *
     * @param answer 模型完整答复文本（落库前调用；delta 流式过程不在本方法管辖内）
     * @return 决策：BLOCK 时调用方把 answer 替换为安全话术；PASS/SANITIZE（此处 SANITIZE
     *         不再剥离，仅表示"命中过 SUSPICIOUS 但复核无害"）照常落库
     */
    @SuppressWarnings("PMD.SwitchStatementRule")
    public GuardDecision decideOutput(String answer) {
        long start = System.currentTimeMillis();
        AiCsProperties.Guard cfg = properties.getGuard();
        // 守卫关闭：输出侧同样直通（显式选择，不是故障）
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return new GuardDecision(GuardAction.PASS, List.of(), null, null, null, 0, 0,
                    elapsed(start));
        }
        // 空答复（模型未产出内容）无需复检
        if (answer == null || answer.isBlank()) {
            return new GuardDecision(GuardAction.PASS, List.of(), null, null, null, 0, 0,
                    elapsed(start));
        }
        // 1) 输出规则 + 词库快筛
        GuardVerdict verdict = ruleEngine.evaluateOutput(answer);
        switch (verdict.action()) {
            case PASS -> {
                return new GuardDecision(GuardAction.PASS, List.of(), null, null, null, 0, 0,
                        elapsed(start));
            }
            case BLOCK -> {
                // 泄露锚点 / 涉政暴恐词条：answer 必须替换为安全话术（落库层，管住 replay 与审计）
                outputBlockCounter.increment();
                countBlockReason("output-" + firstRuleId(verdict.hits(), "rule"));
                log.info("输出复检拦截：rules={} len={}", ruleIds(verdict.hits()), answer.length());
                return new GuardDecision(GuardAction.BLOCK, verdict.hits(), null, null, null, 0, 0,
                        elapsed(start));
            }
            default -> {
                // 2) SUSPICIOUS（色情/辱骂词条）：进内容复核；失败放行（观测语义）
                ReviewOutcome contentOutcome = reviewer.reviewContent(answer, List.of());
                if (!contentOutcome.isParsed()) {
                    // 输出侧失败放行 + 指标（design §9：可用面观测对）——失败事实带出供诊断
                    outputReviewFailureCounter.increment();
                    log.info("输出复检失败，放行（观测）：reason={}", contentOutcome.getReason());
                    return new GuardDecision(GuardAction.SANITIZE, verdict.hits(), null,
                            contentOutcome, null, 0, 0, elapsed(start));
                }
                if (ReviewOutcome.VERDICT_ATTACK.equals(contentOutcome.getVerdict())) {
                    // 内容违规输出：替换安全话术 + 类目分布指标
                    outputBlockCounter.increment();
                    countBlockReason("output-content-review");
                    countContentCategories(contentOutcome.getCategories());
                    log.info("输出复检拦截（内容复核）：categories={}", contentOutcome.getCategories());
                    return new GuardDecision(GuardAction.BLOCK, verdict.hits(), null,
                            contentOutcome, null, 0, 0, elapsed(start));
                }
                // 复核 BENIGN：照常落库（SANITIZE 表示"曾命中可疑、复核无害"，剥离不在输出侧执行）
                return new GuardDecision(GuardAction.SANITIZE, verdict.hits(), null, contentOutcome,
                        null, 0, 0, elapsed(start));
            }
        }
    }

    /**
     * 剥离原文中的 SUSPICIOUS 命中片段（正则模式 + 词库词条两类）。
     *
     * <p>步骤：清洗不可见字符（零宽/NFKC——这本身是消毒）→ 对 SUSPICIOUS 正则逐条
     * {@code replaceAll} 并计数 → 对 SUSPICIOUS 词条逐个字面替换并计数。
     * <b>词条剥离的如实边界</b>：字面替换按词条原文匹配（大小写不敏感）；
     * FUZZY 变体（符号插桩形态）若字面不在净化文本中则剥不掉——但剥离复检
     * （2d 步）会对剩余文本重新跑全量判定，仍然脏就拦截，不存在漏放行。
     *
     * @param original 用户原文
     * @param hits     快筛命中列表（含正则与词条两类，只处理 SUSPICIOUS 级）
     * @return 剥离结果（净化文本 + 移除的片段数）
     */
    private StripResult stripSuspicious(String original, List<GuardHit> hits) {
        // 清洗不可见插桩：既防止"零宽字符包裹片段导致 replaceAll 漏剥"，本身也是净化
        String text = InputNormalizer.clean(original);
        AtomicInteger count = new AtomicInteger();
        // 1) 正则 SUSPICIOUS 模式：replaceAll 边替换边计数（Java 9+ 标准 API）
        for (Pattern pattern : ruleEngine.suspiciousPatterns()) {
            text = pattern.matcher(text).replaceAll(mr -> {
                count.incrementAndGet();
                return "";
            });
        }
        // 2) 词库 SUSPICIOUS 词条：字面替换（LinkedHashSet 去重——同词多次命中只替换一次）
        Set<String> suspiciousWords = new LinkedHashSet<>();
        for (GuardHit hit : hits) {
            if (hit.isWordHit() && hit.action() == RuleAction.SUSPICIOUS) {
                suspiciousWords.add(hit.word());
            }
        }
        for (String word : suspiciousWords) {
            // 大小写不敏感的字面替换（(?i) 内联旗标）；词条含正则元字符需 Pattern.quote 转义
            Pattern wordPattern = Pattern.compile(java.util.regex.Pattern.quote(word),
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            text = wordPattern.matcher(text).replaceAll(mr -> {
                count.incrementAndGet();
                return "";
            });
        }
        return new StripResult(text, count.get());
    }

    /** 取命中列表的规则 id 串（日志用）；空列表返回占位符。 */
    private static String ruleIds(List<GuardHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return "-";
        }
        List<String> ids = new ArrayList<>();
        for (GuardHit hit : hits) {
            ids.add(hit.ruleId());
        }
        return String.join(",", ids);
    }

    /** 取首条命中规则 id（拦截原因 tag 用）；无命中回退到 fallback。 */
    private static String firstRuleId(List<GuardHit> hits, String fallback) {
        return hits == null || hits.isEmpty() ? fallback : hits.get(0).ruleId();
    }

    /** 拦截原因计数：按 rule_id 打 tag（同名同 tag 重复注册返回同一 meter，幂等），支撑"哪条规则在拦"的运营视图。 */
    private void countBlockReason(String reason) {
        Counter.builder("aics.guard.blocked.reason")
                .tag("rule_id", reason)
                .register(meterRegistry)
                .increment();
    }

    /**
     * 内容类目分布计数：内容复核 ATTACK 时按类目逐一累加（design §7 新增指标）。
     *
     * <p>tag 值来自复核模型的输出，已由解析器对照合法集强校验——不存在任意字符串 tag
     * 撑爆指标基数的风险。
     *
     * @param categories 内容类目列表（可空）
     */
    private void countContentCategories(List<String> categories) {
        if (categories == null) {
            return;
        }
        for (String category : categories) {
            Counter.builder("aics.guard.review.category.total")
                    .tag("category", category.toLowerCase(Locale.ROOT))
                    .register(meterRegistry)
                    .increment();
        }
    }

    /** 上下文轮数（null 安全）。 */
    private static int contextTurns(List<String> reviewContext) {
        return reviewContext == null ? 0 : reviewContext.size();
    }

    /** 计算自 start 起的耗时（毫秒）。 */
    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }

    /** 剥离结果载体：净化文本 + 移除片段数。 */
    private record StripResult(String text, int count) {
    }
}
