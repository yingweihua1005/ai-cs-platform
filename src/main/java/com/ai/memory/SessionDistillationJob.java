package com.ai.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.Session;
import com.ai.service.SessionDistillationService;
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
 * 会话蒸馏定时任务（M3-d）：空闲关闭 + 候选蒸馏，统一在这里消费。
 *
 * <p><b>触发与计算解耦</b>：显式关闭 API 与空闲扫描都只做「置 CLOSED」，不直接蒸馏；
 * 蒸馏统一由本任务异步消费，保证多实例安全、失败可重试、主对话链路不受影响。
 *
 * <p><b>多实例铁律</b>：Redis SET NX PX + Lua 校验 token 释放（沿用 MemoryCompensationJob），
 * 多 Pod 下只有一个实例执行扫描；锁 TTL=扫描间隔×2，进程被 kill 后靠 TTL 自愈。
 * 所有数据访问下沉到 {@link SessionDistillationService}（service 层），本 Job 不依赖
 * repository（遵守 ArchUnit 门禁）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionDistillationJob {

    private final SessionDistillationService distillationService;
    private final com.ai.service.DistillationDiagnostics diagnostics;
    private final StringRedisTemplate redisTemplate;
    private final AiCsProperties properties;
    private final MeterRegistry meterRegistry;

    /** 释放脚本：token 一致才删锁（防误删他人锁）。 */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private Counter scannedCounter;
    private Counter closedCounter;

    /** 注册蒸馏扫描可观测计数器（扫描数 / 关闭数）；计数器无状态，多实例各自上报聚合。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        scannedCounter = meterRegistry.counter("aics.distillation.scanned");
        closedCounter = meterRegistry.counter("aics.distillation.closed");
    }

    /**
     * 定时扫描。启动时延迟 5s 先跑一次（覆盖"写完就重启"），周期走配置。
     */
    @Scheduled(initialDelayString = "5000",
            fixedDelayString = "${ai.cs.distillation.scan-interval-ms:60000}")
    public void run() {
        AiCsProperties.Distillation cfg = properties.getDistillation();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return;
        }
        String token = UUID.randomUUID().toString();
        Duration ttl = Duration.ofMillis(Math.max(cfg.getScanIntervalMs() * 2L, 10_000L));
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                RedisKeys.SESSION_DISTILLATION_LOCK, token, ttl);
        if (!Boolean.TRUE.equals(acquired)) {
            log.debug("蒸馏扫描锁被其他实例持有，本轮跳过");
            return;
        }
        try {
            int closed = distillationService.closeIdleSessions(cfg);
            closedCounter.increment(closed);
            distillCandidates(cfg);
        } catch (Exception e) {
            log.error("蒸馏扫描异常：{}", e.getMessage(), e);
        } finally {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(RedisKeys.SESSION_DISTILLATION_LOCK), token);
        }
    }

    /** 扫描 CLOSED 且待蒸馏的会话，逐条蒸馏；单条失败不影响其余。 */
    private void distillCandidates(AiCsProperties.Distillation cfg) {
        List<Session> candidates = distillationService.listDistillCandidates(cfg);
        scannedCounter.increment(candidates.size());
        for (Session s : candidates) {
            try {
                diagnostics.run(s, distillationService);
            } catch (Exception e) {
                // 可重试失败：交给服务层按退避语义落 FAILED + 计数，本轮不阻断其他会话
                distillationService.markFailed(s, e.getClass().getSimpleName());
            }
        }
        if (!candidates.isEmpty()) {
            log.info("蒸馏候选扫描完成：scanned={}", candidates.size());
        }
    }
}
