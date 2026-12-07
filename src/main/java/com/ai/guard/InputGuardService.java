package com.ai.guard;

import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 输入守卫编排：规则快筛 →（可疑时）小模型语义复核 →（判无害时）剥离放行（tasks §5）。
 *
 * <p><b>判定流向单向（spec 硬要求「只收紧不放松」）</b>：
 * <pre>
 * 规则 BLOCK      → 拦截（不进复核）
 * 规则 SUSPICIOUS → 复核 ATTACK    → 升级拦截
 * 规则 SUSPICIOUS → 复核 BENIGN   → 剥离片段 → 复检干净 → 净化文本放行（唯一放松出口）
 * 规则 SUSPICIOUS → 复核失败      → 保守拦截（fail-closed，spec 5.5）
 * 规则 PASS       → 直接放行
 * </pre>
 * 代码里不存在"复核 PASS 覆盖规则结论"的分支，也不存在"复核失败放行"的分支。
 *
 * <p><b>多实例</b>：无共享状态（规则只读、复核是一次同步调用、指标走 Micrometer），
 * 每轮独立判定，各 Pod 行为天然一致。
 *
 * <p><b>剥离的实现选择</b>：不靠归一化文本的命中坐标（归一化会改偏移量），
 * 而是对"原文清洗后"的文本重新执行 SUSPICIOUS 模式替换——确定性操作，无坐标换算风险。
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

    /** 复核延迟与失败率：小模型健康度的旁证指标。 */
    private Timer reviewTimer;
    private Counter reviewFailureCounter;

    /**
     * 构造注入；指标在 {@link #init()} 注册（避免构造期 MeterRegistry 未就绪的时序问题）。
     *
     * @param properties   平台配置（守卫开关与预算）
     * @param ruleEngine   规则引擎（启动期已编译）
     * @param reviewer     复核器（真实小模型实现 / 单测假实现）
     * @param meterRegistry Micrometer 注册表
     */
    public InputGuardService(AiCsProperties properties, GuardRuleEngine ruleEngine,
                             GuardReviewer reviewer, MeterRegistry meterRegistry) {
        this.properties = properties;
        this.ruleEngine = ruleEngine;
        this.reviewer = reviewer;
        this.meterRegistry = meterRegistry;
    }

    /** 注册守卫指标：三级分布 / 拦截原因 / 复核延迟与失败（方案 §5.7）。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.passCounter = meterRegistry.counter("aics.guard.pass.total");
        this.suspiciousCounter = meterRegistry.counter("aics.guard.suspicious.total");
        this.blockedCounter = meterRegistry.counter("aics.guard.blocked.total");
        this.reviewTimer = Timer.builder("aics.guard.review.duration")
                .description("守卫语义复核耗时").register(meterRegistry);
        this.reviewFailureCounter = meterRegistry.counter("aics.guard.review.failure.total");
    }

    /**
     * 对一轮用户输入做出守卫决策（每轮执行线程内、调模型前调用一次）。
     *
     * <p>守卫关闭（enabled=false，仅限本地调试）或输入为空时直接放行；
     * 否则按"快筛 → 复核 → 剥离 → 复检"的状态机推进，任一拦截分支都收敛为 BLOCK。
     *
     * @param userText 用户原文（未归一化；turn.user_message 落库的就是它，D-G-2）
     * @return 最终决策；SANITIZE 时 sanitizedText 非空且复检干净
     */
    public GuardDecision decide(String userText) {
        long start = System.currentTimeMillis();
        AiCsProperties.Guard cfg = properties.getGuard();

        // 显式关闭：直通。生产环境由部署侧保证 enabled=true；关闭是显式选择不是故障
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return new GuardDecision(GuardAction.PASS, List.of(), null, null, 0, elapsed(start));
        }
        // 空输入无可判定内容：放行，交由模型层处理空消息语义
        if (userText == null || userText.isBlank()) {
            return new GuardDecision(GuardAction.PASS, List.of(), null, null, 0, elapsed(start));
        }

        // 1) 规则快筛（引擎内部做截断与归一化；截断只影响判定不影响放行内容）
        GuardVerdict verdict = ruleEngine.evaluate(userText);
        switch (verdict.action()) {
            case PASS -> {
                passCounter.increment();
                return new GuardDecision(GuardAction.PASS, verdict.hits(), null, null, 0, elapsed(start));
            }
            case BLOCK -> {
                // BLOCK 不可被复核推翻：直接拦截，记录首条命中规则便于规则调优
                blockedCounter.increment();
                countBlockReason(firstRuleId(verdict.hits(), "rule"));
                log.info("守卫拦截（规则）：rules={} len={}", ruleIds(verdict.hits()), userText.length());
                return new GuardDecision(GuardAction.BLOCK, verdict.hits(), null, null, 0, elapsed(start));
            }
            default -> {
                // 2) SUSPICIOUS：进小模型语义复核
                suspiciousCounter.increment();
                return decideSuspicious(userText, verdict, start);
            }
        }
    }

    /**
     * 可疑输入的复核与剥离放行流程。
     *
     * <p>复核失败 / 判 ATTACK → 拦截（fail-closed / 升级）；判 BENIGN → 剥离全部
     * SUSPICIOUS 命中片段 → 剥离后为空或复检不干净 → 拦截；否则净化文本放行。
     *
     * @param userText    用户原文
     * @param verdict     快筛结论（SANITIZE 待复核）
     * @param startMillis 守卫起始时间戳（统计总耗时）
     * @return 最终决策
     */
    private GuardDecision decideSuspicious(String userText, GuardVerdict verdict, long startMillis) {
        // 2a) 真实小模型复核（短超时、0 重试）；Timer 观测延迟
        long reviewStart = System.currentTimeMillis();
        ReviewOutcome outcome = reviewer.review(userText);
        reviewTimer.record(System.currentTimeMillis() - reviewStart, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!outcome.isParsed()) {
            // fail-closed（spec 5.5）：复核失败绝不放宽判定，轮次将落明确终态
            reviewFailureCounter.increment();
            blockedCounter.increment();
            countBlockReason("review-failure");
            log.info("守卫拦截（复核失败，保守处理）：reason={}", outcome.getReason());
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, null, 0, elapsed(startMillis));
        }
        if ("ATTACK".equals(outcome.getVerdict())) {
            // 升级拦截：复核确认攻击，规则命中片段不再剥离
            blockedCounter.increment();
            countBlockReason("review-attack");
            log.info("守卫拦截（复核升级）：rules={} verdict=ATTACK", ruleIds(verdict.hits()));
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, null, 0, elapsed(startMillis));
        }

        // 2b) BENIGN：剥离全部 SUSPICIOUS 命中片段（确定性 replaceAll，非坐标裁剪）
        StripResult stripped = stripSuspicious(userText);
        if (stripped.text().isBlank()) {
            // 剥离后没有剩余内容：无意义文本不值得放行，按拦截处理
            blockedCounter.increment();
            countBlockReason(firstRuleId(verdict.hits(), "rule"));
            log.info("守卫拦截（剥离后为空）：rules={}", ruleIds(verdict.hits()));
            return new GuardDecision(GuardAction.BLOCK, verdict.hits(), outcome, null,
                    stripped.count(), elapsed(startMillis));
        }
        // 2c) 剥离复检：出口必须是无 BLOCK 命中的干净文本（防剥离引入边界伪影）
        GuardVerdict recheck = ruleEngine.evaluate(stripped.text());
        if (recheck.action() != GuardAction.PASS) {
            blockedCounter.increment();
            countBlockReason(firstRuleId(recheck.hits(), "rule"));
            log.info("守卫拦截（剥离后复检不干净）：rules={}", ruleIds(recheck.hits()));
            return new GuardDecision(GuardAction.BLOCK, recheck.hits(), outcome, null,
                    stripped.count(), elapsed(startMillis));
        }
        log.info("守卫剥离放行：stripped={} len={}→{}", stripped.count(),
                userText.length(), stripped.text().length());
        return new GuardDecision(GuardAction.SANITIZE, verdict.hits(), outcome,
                stripped.text(), stripped.count(), elapsed(startMillis));
    }

    /**
     * 剥离原文中的 SUSPICIOUS 命中片段。
     *
     * <p>步骤：清洗不可见字符（零宽/NFKC——这本身是消毒）→ 对 SUSPICIOUS 模式逐条
     * {@code replaceAll} 并计数。<b>大小写不敏感</b>（引擎编译时已带 CASE_INSENSITIVE），
     * 因此归一化命中的英文变体在原文上同样能剥掉。
     *
     * @param original 用户原文
     * @return 剥离结果（净化文本 + 移除的片段数）
     */
    private StripResult stripSuspicious(String original) {
        // 清洗不可见插桩：既防止"零宽字符包裹片段导致 replaceAll 漏剥"，本身也是净化
        String text = InputNormalizer.clean(original);
        AtomicInteger count = new AtomicInteger();
        for (Pattern pattern : ruleEngine.suspiciousPatterns()) {
            // replaceAll(Function) 边替换边计数：Java 9+ 标准 API，线程安全仅限本次调用栈
            text = pattern.matcher(text).replaceAll(mr -> {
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

    /** 计算自 start 起的耗时（毫秒）。 */
    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }

    /** 剥离结果载体：净化文本 + 移除片段数。 */
    private record StripResult(String text, int count) {
    }
}
