package com.ai.agent.memory;

import com.ai.config.AiCsProperties;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import redis.clients.jedis.JedisPooled;

/**
 * 收益守卫中间件工厂（2026-12-12 修复 1：领域 Agent 挂载守卫）。
 *
 * <p><b>为什么要有工厂</b>：此前只有主 Agent 在 {@code HarnessAgentRuntime} 里手工 new 守卫，
 * 领域 Agent（{@code DomainAgentRegistry}）完全没挂载——但两者共享同一 Redis state 键空间，
 * 领域轮次会持续累积上下文却永不压缩，长会话下最终撑爆 token。
 *
 * <p>把「构造 CompactionConfig + GuardedCompactionMiddleware」这段收拢到本工厂，
 * 主 Agent 与领域 Agent 都调同一个 {@link #create}——保证守卫语义逐字节一致，
 * 杜绝两处复制粘贴将来改一处漏一处。配置阈值统一来自 {@code ai.cs.compaction}。
 *
 * <p><b>多实例</b>：工厂无状态（只读配置与共享 Bean），返回的中间件也无状态，
 * 失败计数/熔断走 Redis，单例可安全并发。
 *
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
public class GuardedCompactionFactory {

    private final AiCsProperties properties;
    private final CompactionFailureCounter counter;
    private final MeterRegistry meterRegistry;

    /**
     * 构造收益守卫中间件（主 Agent 与领域 Agent 共用同一套语义）。
     *
     * @param wsManagerRef    WorkspaceManager 延迟引用（build() 之后才能从 agent 取到）
     * @param compactionModel 用于生成摘要的模型（主线程=primary，领域=领域 primary）
     * @param jedis           Redis 连接池（失败计数跨实例共享，由调用方按其 Redis 来源传入）
     * @return 配置好阈值的守卫中间件
     */
    public GuardedCompactionMiddleware create(Supplier<WorkspaceManager> wsManagerRef,
                                              Model compactionModel,
                                              JedisPooled jedis) {
        AiCsProperties.Compaction cc = properties.getCompaction();
        return new GuardedCompactionMiddleware(
                wsManagerRef, compactionModel, guardConfig(cc),
                counter, jedis,
                cc.getMinShrinkRatio(), cc.getMaxConsecutiveFailures(),
                Duration.ofHours(cc.getFailureTtlHours()), meterRegistry);
    }

    /**
     * SDK 侧「常规永不触发」配置：仅保留应急兜底 hook，常规压缩由 order=2 守卫独占。
     */
    public CompactionConfig sdkNeverTrigger() {
        AiCsProperties.Compaction cc = properties.getCompaction();
        return CompactionConfig.builder()
                .triggerTokens(Integer.MAX_VALUE)
                .triggerMessages(Integer.MAX_VALUE)
                .keepTokens(cc.getKeepTokens())
                .build();
    }

    /**
     * 守卫侧真实 CompactionConfig：阈值来自 {@code ai.cs.compaction} 配置，可因环境调参。
     */
    private CompactionConfig guardConfig(AiCsProperties.Compaction cc) {
        CompactionConfig.Builder builder = CompactionConfig.builder()
                .triggerTokens(cc.getTriggerTokens())
                .keepTokens(cc.getKeepTokens());
        if (cc.getTriggerMessages() != null) {
            builder.triggerMessages(cc.getTriggerMessages());
        }
        return builder.build();
    }
}
