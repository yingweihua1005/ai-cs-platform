package com.ai.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * token 可观测指标（tasks 3.4，spec observability-baseline）。
 *
 * <p><b>标签约束（防高基数）</b>：只带 {@code model} 与 {@code stage} 两个有界标签——
 * 绝不把 turnId / tenantId / userId 放进指标标签（每个用户一个时间序列会打爆 Prometheus）。
 * 按租户/用户的用量统计走 turn 表 SQL 聚合，不走指标。
 *
 * <p><b>指标清单</b>：
 * <ul>
 *   <li>{@code aics.model.token.input/output/total}：token 用量 Counter，按 model/stage 累加。</li>
 *   <li>{@code aics.model.quota.rejected.total}：用户日额度拒绝次数（无标签）。</li>
 *   <li>{@code aics.model.quota.redis_failure}：准入读账本失败次数（无标签，fail-closed 信号）。</li>
 *   <li>{@code aics.model.call.failed.total}：模型调用最终失败次数（tasks 3.2，重试耗尽后计数，
 *       按 model/stage 标签；重试过程见 SDK WARN 日志）。</li>
 * </ul>
 *
 * <p>指标是观测数据：任何一次计数失败都不影响业务（Prometheus 拉取是旁路）。
 *
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
public class TokenMetrics {

    private final MeterRegistry registry;

    /** 记录一次模型调用的 token 用量（幂等去重后由调用方传入）。 */
    public void recordTokens(String model, String stage, int input, int output, int total) {
        counter("aics.model.token.input", model, stage).increment(input);
        counter("aics.model.token.output", model, stage).increment(output);
        counter("aics.model.token.total", model, stage).increment(total);
    }

    /** 用户日额度拒绝 +1（整轮拒绝，非截断）。 */
    public void recordQuotaRejected() {
        registry.counter("aics.model.quota.rejected.total").increment();
    }

    /** 准入读 Redis 失败 +1（fail-closed 信号，运维需告警）。 */
    public void recordRedisFailure() {
        registry.counter("aics.model.quota.redis_failure").increment();
    }

    /**
     * 模型调用失败 +1（tasks 3.2 重试可观测）。
     *
     * <p>记的是<b>重试耗尽后的最终失败</b>（不是每次重试）——SDK 重试过程本身有
     * WARN 日志（Retrying model request...）可查，这里只统计到达终态的失败，
     * 与降级/FALLBACK 收口一一对应。stage=primary 失败后若降级成功，本指标仍 +1
     * （主链路确实失败过），降级结果另由轮次终态体现。
     */
    public void recordModelFailure(String model, String stage) {
        counter("aics.model.call.failed.total", model, stage).increment();
    }

    /**
     * 取（或建）带 model/stage 标签的 Counter。
     *
     * <p>Micrometer 的 {@code registry.counter(name, tags...)} 对同名同标签返回同一实例，
     * 无需自己缓存 Map（进程内 Map 也违反多实例前提）。
     */
    private Counter counter(String name, String model, String stage) {
        return registry.counter(name,
                "model", model == null ? "unknown" : model,
                "stage", stage == null ? "unknown" : stage);
    }
}
