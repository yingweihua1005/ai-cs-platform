package com.ai.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.service.LongTermMemoryService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 长期记忆向量化补偿任务（M2-e）：扫描 PENDING/FAILED 行重推 embed + ES upsert。
 *
 * <p><b>多实例铁律</b>：定时扫描加 Redis 分布式锁（SET NX PX + Lua 校验 token 释放），
 * 多 Pod 下只有一个实例执行扫描，不会重复 embed/ES 写入（ES 按 _id 幂等，但避免浪费）。
 * 锁 TTL 设为扫描间隔的 2 倍，进程被 kill 后靠 TTL 自愈，不依赖进程内状态。
 *
 * <p><b>事实源不回滚</b>：补偿只推进 embed/ES，MySQL 条目始终保留；ES 恢复后记忆召回自动生效。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemoryCompensationJob {

    private final LongTermMemoryService memoryService;
    private final StringRedisTemplate redisTemplate;
    private final AiCsProperties properties;
    private final MeterRegistry meterRegistry;

    /** 释放脚本：token 一致才删锁（与 SessionLease 同款，防误删）。 */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private Counter scannedCounter;
    private Counter compensatedCounter;

    /** 注册补偿任务可观测计数器（扫描数 / 成功补偿数），仅计数不改变补偿行为。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.scannedCounter = meterRegistry.counter("aics.memory.compensation.scanned");
        this.compensatedCounter = meterRegistry.counter("aics.memory.compensation.compensated");
    }

    /**
     * 定时补偿。fixedDelayString 走配置（SpEL 读 ai.cs.memory.compensation-interval-ms），
     * 启动时先跑一次（initialDelay=5s）以覆盖"写完就重启"的场景。
     */
    @Scheduled(initialDelayString = "5000",
            fixedDelayString = "${ai.cs.memory.compensation-interval-ms:30000}")
    public void run() {
        AiCsProperties.Memory cfg = properties.getMemory();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return;
        }
        String token = UUID.randomUUID().toString();
        Duration ttl = Duration.ofMillis(Math.max(cfg.getCompensationIntervalMs() * 2L, 10_000L));
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                RedisKeys.MEMORY_COMPENSATION_LOCK, token, ttl);
        if (!Boolean.TRUE.equals(acquired)) {
            log.debug("补偿任务锁被其他实例持有，本轮跳过");
            return;
        }
        try {
            List<LongTermMemory> pending = memoryService.listPendingForCompensation(cfg.getCompensationBatchSize());
            scannedCounter.increment(pending.size());
            if (pending.isEmpty()) {
                return;
            }
            int ok = 0;
            for (LongTermMemory memory : pending) {
                // attempt 取实体持久化的连续失败数 +1（首次为 1），不再固定传 1：
                // 固定传 1 会使 LongTermMemoryService 里的 attempt>=maxRetries 永假，FAILED/告警失效。
                // 计数落 MySQL，多实例下任一 Pod 都能读到真实累计值（缺陷修复）。
                int prior = memory.getEmbeddingAttempts() == null ? 0 : memory.getEmbeddingAttempts();
                int attempt = prior + 1;
                if (memoryService.compensate(memory, attempt)) {
                    ok++;
                }
            }
            compensatedCounter.increment(ok);
            log.info("记忆补偿扫描完成：scanned={} compensated={}", pending.size(), ok);
        } catch (Exception e) {
            log.error("记忆补偿扫描异常：{}", e.getMessage(), e);
        } finally {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(RedisKeys.MEMORY_COMPENSATION_LOCK), token);
        }
    }
}
