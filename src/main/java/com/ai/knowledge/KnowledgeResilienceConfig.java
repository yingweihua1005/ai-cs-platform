package com.ai.knowledge;

import com.ai.knowledge.KnowledgeUnavailableException.Reason;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 知识检索韧性装配（R2，tasks 2.5）：熔断器 + 有限重试。
 *
 * <p><b>为什么不用 resilience4j 的注解式（{@code @CircuitBreaker}）或 {@code Retry} 装饰器</b>：
 * 本链路的失败语义要求<b>精确控制每一次尝试的归因与重试边界</b>（401/业务码非 0/429 绝不重试、
 * 只有暂时性故障重试），注解式声明配置表达不了；更关键的是诊断节点要如实记录
 * 「实际尝试次数」，而 {@code Retry} 装饰器会把 attempts 藏在内部。
 * 因此本类<b>只</b>注册 {@link CircuitBreaker}（负责「别再往一个已经挂掉的服务上打请求」），
 * 重试由 {@link KnowledgeSearchService} 用显式循环实现，可重试判定复用本类的
 * {@link #retryable} 单一事实源。
 *
 * <p><b>多实例语义（design §5 已显式承认）</b>：熔断器状态是**进程内的**——每个 Pod 各自
 * 统计自己的失败率，因此同一时刻不同 Pod 的熔断状态可能不一致。这是有意的局部状态：
 * 跨实例的全局一致性由 Redis 配额计数（{@link KnowledgeRateLimiter}）与 8083 侧限流保证，
 * 熔断器只负责「本 Pod 别再往一个已经挂掉的服务上打请求」。
 *
 * <p><b>重试边界（design §4）</b>：只对暂时性故障重试（连接失败 / 超时 / 5xx）；
 * 鉴权失败、业务码非 0、429 限流、响应格式错误**一律不重试**——重试它们只会加剧故障
 * （429 再重试只会让限流更严）或纯粹浪费（401 重试 3 次结果一样）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Configuration
public class KnowledgeResilienceConfig {

    /** 熔断器名称：同时作为指标标签 {@code name} 的取值。 */
    public static final String CIRCUIT_NAME = "knowledge";

    /**
     * 算作「暂时性故障」的原因集合：只有这些才允许重试。
     *
     * <p>其余原因（{@code AUTH} / {@code BIZ_ERROR} / {@code RATE_LIMITED} /
     * {@code MALFORMED_RESPONSE} / {@code HTTP_4XX} / {@code LOCAL_QUOTA} /
     * {@code QUOTA_UNAVAILABLE} / {@code CIRCUIT_OPEN} / {@code INTERRUPTED}）
     * 重试都没有意义或有害，必须一次就失败。
     */
    private static final Set<Reason> RETRYABLE = Set.of(
            Reason.CONNECT, Reason.TIMEOUT, Reason.HTTP_5XX);

    /**
     * 熔断器注册表。
     *
     * <p>阈值（design §11 Q6 默认值）：滑动窗口 10 次、失败率 ≥50%、等待 30s、半开 3 次。
     * {@code recordException} 判定为失败的条件是「抛了 {@link KnowledgeUnavailableException}」——
     * 熔断只关心 8083 侧是否健康，平台侧配额拒绝（{@code LOCAL_QUOTA}）不应计入熔断统计，
     * 否则单租户刷爆配额会把整个 8083 熔断掉，影响所有租户。
     *
     * @param meterRegistry Micrometer 注册表，用于把熔断状态暴露成指标
     * @return 熔断器注册表
     */
    @Bean
    public CircuitBreakerRegistry knowledgeCircuitBreakerRegistry(MeterRegistry meterRegistry) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50.0F)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(3)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                // 只有 8083 侧故障计入熔断统计：平台侧配额拒绝（LOCAL_QUOTA /
                // QUOTA_UNAVAILABLE）不是 8083 的问题，计入会让单租户刷配额熔断掉整个服务
                .recordException(t -> t instanceof KnowledgeUnavailableException k
                        && k.getReason() != Reason.LOCAL_QUOTA
                        && k.getReason() != Reason.QUOTA_UNAVAILABLE)
                .build();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(config);
        // 暴露 resilience4j.circuitbreaker.state{name=knowledge}，否则熔断是否触发只能靠猜
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        return registry;
    }

    /**
     * 知识检索专用熔断器。
     *
     * @param registry 熔断器注册表
     * @return 熔断器实例（无状态句柄，状态在 registry 内）
     */
    @Bean
    public CircuitBreaker knowledgeCircuitBreaker(CircuitBreakerRegistry registry) {
        return registry.circuitBreaker(CIRCUIT_NAME);
    }

    /**
     * 判断某个失败原因是否允许重试。
     *
     * <p>本方法是「哪些失败可以重试」的<b>唯一事实源</b>：{@link KnowledgeSearchService} 的
     * 重试循环与本类的熔断配置都从这里取判定，避免两处各写一份后漂移。
     *
     * @param reason 失败原因
     * @return true 表示属于暂时性故障、可重试
     */
    public static boolean retryable(Reason reason) {
        return RETRYABLE.contains(reason);
    }
}
