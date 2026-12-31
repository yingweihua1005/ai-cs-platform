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
 * 按平台统一配置装配上下文压缩收益守卫。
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
     * 构造收益守卫中间件。
     *
     * @param wsManagerRef    WorkspaceManager 延迟引用（build() 之后才能从 agent 取到）
     * @param compactionModel 用于生成摘要的模型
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
