package com.ai.knowledge;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 知识检索指标（R2，tasks 5.1）。
 *
 * <p><b>标签有界纪律</b>（与 {@code TokenMetrics} 一致）：标签只放**有界枚举**
 * （{@code outcome} / {@code decision} / {@code reason}），**绝不放 turnId / tenantId /
 * userId**——高基数标签会让 Prometheus 内存爆掉。按租户/用户的检索量统计走
 * {@code turn_diagnostic} SQL 聚合，不走指标标签。
 *
 * <p><b>为什么要缓存 Counter/Timer 实例</b>：Micrometer 每次 {@code registry.counter(...)}
 * 都要走一次 meter id 查找；按 (outcome, decision, reason) 组合缓存后，热路径只是
 * 一次 map 读 + 一次 increment。缓存键是标签拼接串，基数受枚举约束，天然有界。
 *
 * <p><b>多实例</b>：指标走 Micrometer 全局注册表，由 Prometheus 抓取时各 Pod 各自上报，
 * 聚合在查询侧——本类不持有任何需要跨实例一致的状态。
 *
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
public class KnowledgeMetrics {

    /** 调用结果标签：HIT=有依据 / EMPTY=无命中或策略拦截 / UNAVAILABLE=不可用。 */
    public static final String OUTCOME_HIT = "HIT";

    /** 无命中或被策略拦截（8083 正常返回判定，但不是 ANSWER_FROM_EVIDENCE）。 */
    public static final String OUTCOME_EMPTY = "EMPTY";

    /** 检索不可用（网络/超时/鉴权/配额/熔断等）。 */
    public static final String OUTCOME_UNAVAILABLE = "UNAVAILABLE";

    /** decision 缺失时的标签值（不可用场景没有判定）。 */
    public static final String DECISION_NA = "NA";

    private static final java.util.Set<String> DECISIONS =
            java.util.Set.of("ANSWER_FROM_EVIDENCE", "ESCALATE", "BLOCKED_BY_POLICY");
    private static final java.util.Set<String> LEVELS = java.util.Set.of("HIGH", "MEDIUM", "LOW");
    private final MeterRegistry meterRegistry;

    /** 外部协议扩展不能无界增加标签，也不得把异常报文当判定存储。 */
    static String decisionLabel(String value) {
        return value != null && DECISIONS.contains(value) ? value : DECISION_NA;
    }

    /** 未识别的置信度统一记为未知。 */
    static String confidenceLabel(String value) {
        return value != null && LEVELS.contains(value) ? value : DECISION_NA;
    }

    /** 计数缓存：键为 {@code outcome|decision} 或 {@code outcome|decision|reason}。 */
    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<>();

    /** 计时缓存：键为 outcome。 */
    private final ConcurrentHashMap<String, Timer> timers = new ConcurrentHashMap<>();

    /**
     * 记录一次成功检索（8083 正常返回判定）。
     *
     * @param decision   8083 判定（ANSWER_FROM_EVIDENCE / ESCALATE / BLOCKED_BY_POLICY）
     * @param confidence 判定置信度（HIGH / MEDIUM / LOW）
     * @param elapsedMs  平台侧观测的端到端耗时（毫秒，含网络往返）
     */
    public void recordSuccess(String decision, String confidence, long elapsedMs) {
        // outcome 由 decision 推导：只有 ANSWER_FROM_EVIDENCE 算「有依据」，
        // ESCALATE 与 BLOCKED_BY_POLICY 都是「8083 正常给了判定但没依据」，归 EMPTY
        String outcome = "ANSWER_FROM_EVIDENCE".equals(decision) ? OUTCOME_HIT : OUTCOME_EMPTY;
        // confidence 也进标签：它是有界枚举（HIGH/MEDIUM/LOW），且是判断「召回质量下滑」
        // 的关键维度（同样的 decision，置信度从 HIGH 掉到 LOW 说明知识库在退化）
        counter(outcome, decisionLabel(decision), "none", confidenceLabel(confidence)).increment();
        timer(outcome).record(Math.max(0L, elapsedMs), TimeUnit.MILLISECONDS);
    }

    /**
     * 记录一次不可用（抛 {@link KnowledgeUnavailableException} 的路径）。
     *
     * @param reason    失败原因枚举
     * @param elapsedMs 平台侧观测的耗时（毫秒）
     */
    public void recordUnavailable(KnowledgeUnavailableException.Reason reason, long elapsedMs) {
        // 不可用场景没有 decision/confidence，标签填 NA 以保持标签维度始终存在（避免 Prometheus
        // 查询时因标签缺失导致 series 匹配不上）
        counter(OUTCOME_UNAVAILABLE, DECISION_NA, reason.name(), DECISION_NA).increment();
        timer(OUTCOME_UNAVAILABLE).record(Math.max(0L, elapsedMs), TimeUnit.MILLISECONDS);
    }

    /**
     * 记录一次重试（仅暂时性故障会触发）。
     *
     * @param reason 触发重试的原因（CONNECT / TIMEOUT / HTTP_5XX）
     */
    public void recordRetry(KnowledgeUnavailableException.Reason reason) {
        meterRegistry.counter("aics.knowledge.retry.total", "reason", reason.name()).increment();
    }

    /**
     * 取（或创建）调用计数。
     *
     * @param outcome    调用结果标签
     * @param decision   8083 判定；不可用时为 {@link #DECISION_NA}
     * @param reason     失败原因；成功时传 {@code "none"}
     * @param confidence 判定置信度；不可用时为 {@link #DECISION_NA}
     * @return 计数实例
     */
    private Counter counter(String outcome, String decision, String reason, String confidence) {
        String key = outcome + "|" + decision + "|" + reason + "|" + confidence;
        return counters.computeIfAbsent(key, k -> meterRegistry.counter(
                "aics.knowledge.call.total",
                "outcome", outcome,
                "decision", decision,
                "reason", reason,
                "confidence", confidence));
    }

    /**
     * 取（或创建）耗时计时器。
     *
     * @param outcome 调用结果标签
     * @return 计时器实例
     */
    private Timer timer(String outcome) {
        return timers.computeIfAbsent(outcome, k -> meterRegistry.timer(
                "aics.knowledge.call.duration", "outcome", outcome));
    }
}
