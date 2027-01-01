package com.ai.service;

import com.ai.common.RedisKeys;
import com.ai.common.TenantContext;
import com.ai.config.DiagnosticSettings;
import com.ai.diagnostic.TurnTrace;
import com.ai.entity.Session;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 关会话后的独立执行记录。只跟随已有调度和业务操作，追踪故障不能触发二次蒸馏。
 * @author ai-cs-platform
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DistillationDiagnostics {
    private static final String SEP = ":";
    private final DiagnosticSettings settings;
    private final MeterRegistry metrics;
    private final StringRedisTemplate redis;
    private final ModelMessageStore messages;

    /** 使用服务端会话归属，不接受外部指定身份。 */
    private String key(TenantContext.Identity owner, String session) {
        return RedisKeys.DISTILL_TRACE + owner.getTenantId() + SEP + owner.getUserId() + SEP + session;
    }

    /** 由既有的分布式单执行者调用，未启用追踪时直接运行原业务。 */
    public void run(Session session, SessionDistillationService service) throws Exception {
        if (!settings.isEnabled() || !settings.isCapture()) {
            service.distill(session);
            return;
        }
        var trace = TurnTrace.distillation(session, settings, metrics);
        boolean completed = false;
        try (var scope = trace.root().enter()) {
            var outcome = service.distill(session);
            trace.root().attr("memoryCount", outcome.memoriesWritten());
            completed = true;
        } finally {
            store(session, trace, completed);
        }
    }

    /** 先固化元数据，调试原文另行加密。只保存最新尝试，历史次数从业务表读取。 */
    private void store(Session session, TurnTrace trace, boolean completed) {
        String id = session.getId().toString();
        try {
            TenantContext.set(session.getTenantId(), session.getUserId());
            String data = trace.sealSession(completed ? "OK" : "FAILED", completed ? "蒸馏已完成" : "蒸馏未完成");
            redis.opsForValue().set(key(TenantContext.current(), id), data, Duration.ofDays(settings.getRetentionDays()));
            messages.save("session:" + id, trace);
        } catch (RuntimeException failure) {
            metrics.counter("aics.diagnostic.distillation.failure").increment();
            log.warn("会话蒸馏诊断暂存失败 sessionId={} cause={}", id, failure.getClass().getSimpleName());
        } finally {
            TenantContext.clear();
        }
    }

    /** 只在租户内轮次查询通过后按实际归属读取，原文不可随元数据返回。 */
    public String read(TenantContext.Identity owner, String session) {
        return redis.opsForValue().get(key(owner, session));
    }
}
