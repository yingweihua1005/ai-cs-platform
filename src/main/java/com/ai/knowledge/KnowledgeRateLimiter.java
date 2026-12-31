package com.ai.knowledge;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.knowledge.KnowledgeUnavailableException.Reason;
import java.time.Duration;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 知识检索配额闸门（R2，tasks 2.4）：每租户频率上限 + 并发上限，Redis 共享计数。
 *
 * <p><b>为什么必须放 Redis</b>（CONSTITUTION §5）：多实例部署下，若计数放 JVM 内存，
 * N 个 Pod 会把限流放大 N 倍——配置的「每分钟 60 次」实际变成 60N 次，
 * {@code cs-client} 的 {@code qps=100} 会被瞬间打满，进而连累共用同一凭证的 8080 平台。
 *
 * <p><b>为什么 fail-closed</b>（design §4 显式决策）：Redis 不可用时**拒绝检索**而不是
 * 放行。理由：8083 侧 {@code cs-client} 的 qps=100 是**与 8080 共享**的，
 * 平台侧闸门失效等于把共享配额的护栏拆掉——一旦 8083 被打满，8080 的知识注入会一起挂。
 * 而拒绝检索的后果是「本轮无知识依据」，模型会如实告知不可用，远好于「两个平台同时雪崩」。
 *
 * <p><b>并发计数的自愈</b>：并发槽位靠 {@code INCR}/{@code DECR} 配对，正常路径由
 * {@link #release} 精确回收；TTL 只是进程崩溃后的兜底（25h），不是主要回收机制。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeRateLimiter {

    /** 分钟窗口毫秒数：频率计数按分钟分桶，天然滚动。 */
    private static final long MINUTE_MS = 60_000L;

    /** 并发计数兜底 TTL：进程崩溃后最多 25h 自愈（正常由 release 精确回收）。 */
    private static final Duration CONCURRENT_FALLBACK_TTL = Duration.ofHours(25);

    /** 原子自增并在首次（计数为 1）时设置 TTL——与 {@code TurnRateLimiter} 同款 Lua。 */
    private static final DefaultRedisScript<Long> INCR_WITH_TTL = new DefaultRedisScript<>(
            "local n = redis.call('incr', KEYS[1]) "
                    + "if n == 1 then redis.call('pexpire', KEYS[1], ARGV[1]) end "
                    + "return n",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final AiCsProperties properties;

    /**
     * 申请检索配额：频率与并发两道闸门都通过才算允许。
     *
     * <p>调用方**必须**在 {@code finally} 里调 {@link #release} 释放并发槽位
     * （成功/失败/异常三条路径都要释放），否则并发计数会持续偏高直到 TTL 自愈。
     *
     * @param tenantId 租户 ID（配额键；按租户隔离，单租户打满不影响其他租户）
     * @throws KnowledgeUnavailableException 频率超限、并发超限或 Redis 不可用
     */
    public void acquire(long tenantId) {
        AiCsProperties.Knowledge cfg = properties.getKnowledge();
        long bucket = System.currentTimeMillis() / MINUTE_MS;
        String rateKey = RedisKeys.knowledgeRate(tenantId, bucket);
        String concurrentKey = RedisKeys.knowledgeConcurrent(tenantId);

        Long rateCount;
        try {
            rateCount = redisTemplate.execute(INCR_WITH_TTL, List.of(rateKey),
                    String.valueOf(MINUTE_MS));
        } catch (Exception e) {
            // fail-closed：Redis 不可用时拒绝检索，不放行（理由见类注释）
            log.error("知识检索频率配额判定失败（Redis 不可用），按 fail-closed 拒绝：err={}",
                    e.getClass().getSimpleName());
            throw new KnowledgeUnavailableException(Reason.QUOTA_UNAVAILABLE, "rate_check", e);
        }
        if (rateCount == null || rateCount > cfg.getMaxPerMinute()) {
            // 频率超限：计数已增但请求被拒——多出的这一次计数不影响正确性（窗口内本就超限），
            // 不回退可避免额外的 Redis 往返
            throw new KnowledgeUnavailableException(Reason.LOCAL_QUOTA,
                    "rate>" + cfg.getMaxPerMinute());
        }

        Long concurrentCount;
        try {
            concurrentCount = redisTemplate.opsForValue().increment(concurrentKey);
            if (concurrentCount != null && concurrentCount == 1L) {
                // 首次计数设兜底 TTL：崩溃后最多 25h 自愈，正常由 release 减到 0 删除
                redisTemplate.expire(concurrentKey, CONCURRENT_FALLBACK_TTL);
            }
        } catch (Exception e) {
            log.error("知识检索并发配额判定失败（Redis 不可用），按 fail-closed 拒绝：err={}",
                    e.getClass().getSimpleName());
            throw new KnowledgeUnavailableException(Reason.QUOTA_UNAVAILABLE, "concurrent_check", e);
        }
        if (concurrentCount == null || concurrentCount > cfg.getMaxConcurrent()) {
            // 超配额：把刚加的计数减回去，避免被拒绝的请求也占用并发额度
            safeDecrement(concurrentKey);
            throw new KnowledgeUnavailableException(Reason.LOCAL_QUOTA,
                    "concurrent>" + cfg.getMaxConcurrent());
        }
    }

    /**
     * 释放并发槽位（{@code finally} 中调用，成功/失败/异常三条路径都要调）。
     *
     * <p>释放失败只记日志不影响轮次：并发计数有 25h TTL 兜底自愈，
     * 观测数据不该让业务轮次失败。
     *
     * @param tenantId 租户 ID
     */
    public void release(long tenantId) {
        safeDecrement(RedisKeys.knowledgeConcurrent(tenantId));
    }

    /**
     * 递减并发计数并清理归零键。
     *
     * @param key 并发计数键
     */
    private void safeDecrement(String key) {
        try {
            Long count = redisTemplate.opsForValue().decrement(key);
            if (count != null && count <= 0) {
                // 归零即删：避免大量租户键长期驻留（TTL 25h 只是崩溃兜底，不是回收机制）
                redisTemplate.delete(key);
            }
        } catch (Exception e) {
            // 释放失败只记日志：计数有 TTL 兜底，不值得让业务轮次失败
            log.warn("知识检索并发槽位释放失败（TTL 将兜底自愈）：err={}", e.getClass().getSimpleName());
        }
    }
}
