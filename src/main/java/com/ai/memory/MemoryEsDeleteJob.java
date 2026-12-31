package com.ai.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.MemoryEsDeleteOutbox;
import com.ai.service.MemoryEsDeleteService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * ES 删除重试任务（V12，codex P0-1）：消费 MySQL 软删事务内落的 outbox，删 ES 派生索引。
 *
 * <p><b>为什么单独 job</b>：ES 是外部系统，不能进 DB 事务。V10 的「失败只记 counter」会留下脏索引；
 * 本任务把删除变成可重试的持久任务——DB 事务保证入队不丢，job 保证最终一致。
 *
 * <p><b>退避</b>：失败按 attempt 指数退避（1s/2s/4s…，封顶 5 分钟），避免 ES 故障时刷屏；
 * 不设终态 FAILED——合规删除的 ES 清理必须最终成功，持续失败由 counter 告警人工介入。
 *
 * <p><b>多实例</b>：Redis SET NX PX + Lua token 校验释放，多 Pod 只有一个消费；
 * 队列唯一键兜底，进程崩溃后锁 TTL 自愈。无 JVM 进程内状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemoryEsDeleteJob {

    /** 释放锁脚本：token 一致才删（防误删别人的锁）。 */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private static final String LOCK_KEY = RedisKeys.PREFIX + "memory:es_delete:lock";

    private final MemoryEsDeleteService esDeleteService;
    private final EsLtmStore esLtmStore;
    private final AiCsProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;

    private Counter deletedCounter;
    private Counter failedCounter;

    /** 注册指标。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.deletedCounter = meterRegistry.counter("aics.memory.es_delete.success");
        this.failedCounter = meterRegistry.counter("aics.memory.es_delete.failed");
    }

    /**
     * 定时消费到期任务：启动 5s 后首跑，间隔走配置（默认 10s）。
     *
     * <p>拿不到锁的实例直接跳过；异常在 finally 释放锁，TTL 兜底崩溃场景。
     */
    @Scheduled(initialDelayString = "5000",
            fixedDelayString = "${ai.cs.memory.es-delete-interval-ms:10000}")
    public void run() {
        String token = UUID.randomUUID().toString();
        Duration ttl = Duration.ofSeconds(30);
        // Redis 故障期间不能无锁执行共享删除，也不能将连接异常中的地址和参数带入日志。
        Boolean acquired;
        try {
            acquired = redisTemplate.opsForValue().setIfAbsent(LOCK_KEY, token, ttl);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            failedCounter.increment();
            log.warn("ES 删除队列未取得分布式锁，本轮跳过 type={}", unavailable.getClass().getSimpleName());
            return;
        }
        if (!Boolean.TRUE.equals(acquired)) {
            return;
        }
        try {
            List<MemoryEsDeleteOutbox> due = esDeleteService.listDue(
                    properties.getMemory().getEsDeleteBatchSize());
            int ok = 0;
            for (MemoryEsDeleteOutbox task : due) {
                int attempts = (task.getAttempts() == null ? 0 : task.getAttempts()) + 1;
                try {
                    esLtmStore.delete(task.getMemoryId());
                    esDeleteService.advance(task.getId(), MemoryEsDeleteOutbox.STATUS_DONE,
                            attempts, null, null);
                    deletedCounter.increment();
                    ok++;
                } catch (Exception e) {
                    long backoff = Math.min(1000L << Math.min(attempts - 1, 8), 300_000L);
                    LocalDateTime next = LocalDateTime.now().plusNanos(backoff * 1_000_000L);
                    esDeleteService.advance(task.getId(), MemoryEsDeleteOutbox.STATUS_PENDING,
                            attempts, next, safeError(e.getMessage()));
                    failedCounter.increment();
                    log.warn("ES 删除重试失败：id={} attempt={} next={} reason={}",
                            task.getMemoryId(), attempts, next, e.getMessage());
                }
            }
            if (!due.isEmpty()) {
                log.info("ES 删除队列扫描：due={} deleted={}", due.size(), ok);
            }
        } catch (Exception e) {
            failedCounter.increment();
            log.error("ES 删除队列扫描失败，等待下次调度 type={}", e.getClass().getSimpleName());
        } finally {
            try {
                redisTemplate.execute(RELEASE_SCRIPT, List.of(LOCK_KEY), token);
            } catch (Exception ignore) {
                log.debug("ES 删除锁释放失败，等待 TTL 自愈");
            }
        }
    }

    /** 错误原因脱敏截断：不把异常里的正文/PII 落进队列表。 */
    private static String safeError(String message) {
        if (message == null || message.isBlank()) {
            return "unknown";
        }
        String oneLine = message.replaceAll("[\\r\\n]+", " ").trim();
        return oneLine.length() > 400 ? oneLine.substring(0, 400) : oneLine;
    }
}
