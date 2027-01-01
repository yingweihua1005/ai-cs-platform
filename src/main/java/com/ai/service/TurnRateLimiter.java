package com.ai.service;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import java.time.Duration;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 轮次限流与租户并发配额（tasks 2.2 / 9.4）。
 *
 * <p>两类限流都放 Redis 共享计数，多实例下同一用户/租户的配额跨 Pod 合并生效——
 * 若放 JVM 内存，5 个 Pod 会把限流放大 5 倍（CONSTITUTION §5）。
 *
 * <p>计数用 INCR + EXPIRE：首次计数时设置窗口 TTL，窗口到期自动清零。
 * 用 Lua 把「INCR + 首次设 TTL」合成原子操作，避免并发下计数已增但 TTL 没设、
 * 导致键永久残留（那样限流会永远生效，用户再也提不了问）。
 *
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
public class TurnRateLimiter {
    private static final String RELEASE = "release";
    private static final String RENEW = "renew";


    private final StringRedisTemplate redisTemplate;
    private final AiCsProperties properties;

    /** 评测部署强制新会话，数据库生成的 sessionId 即独占槽位成员。Redis 服务端时间消除时钟偏差。 */
    private static final DefaultRedisScript<Long> SLOT = new DefaultRedisScript<>("""
            local time=redis.call('TIME')
            local now=tonumber(time[1])*1000+math.floor(tonumber(time[2])/1000)
            redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now)
            if ARGV[1]=='release' then return redis.call('ZREM',KEYS[1],ARGV[2]) end
            local seen=redis.call('ZSCORE',KEYS[1],ARGV[2])
            if not seen and (ARGV[1]=='renew' or redis.call('ZCARD',KEYS[1])>=tonumber(ARGV[3])) then
              return 0
            end
            redis.call('ZADD',KEYS[1],now+60000,ARGV[2])
            redis.call('PEXPIRE',KEYS[1],61000)
            return 1
            """, Long.class);

    /** 按会话申请、续期或释放。普通租户保留原配额键，评测租户禁止合并式问答。 */
    public boolean slot(long tenant, long session, String operation) {
        if (!properties.getEvaluation().reserved(tenant)) {
            if (RELEASE.equals(operation)) {
                releaseTenantSlot(tenant);
                return true;
            }
            return RENEW.equals(operation) || acquireTenantSlot(tenant);
        }
        return Long.valueOf(1).equals(redisTemplate.execute(SLOT,
                List.of(RedisKeys.tenantConcurrent(tenant) + ":eval"), operation,
                Long.toString(session), Integer.toString(properties.getCapacity().getTenantMaxConcurrentTurns())));
    }

    /** 原子自增并在首次（计数为 1）时设置 TTL。 */
    private static final DefaultRedisScript<Long> INCR_WITH_TTL = new DefaultRedisScript<>(
            "local n = redis.call('incr', KEYS[1]) " +
            "if n == 1 then redis.call('pexpire', KEYS[1], ARGV[1]) end " +
            "return n",
            Long.class);

    /**
     * 用户每分钟提交频率限流。
     *
     * @return true=允许；false=超限（上层抛 RATE_LIMITED）
     */
    public boolean allowUser(Long tenantId, String userId) {
        long bucket = System.currentTimeMillis() / 60_000L;
        String key = RedisKeys.userRate(tenantId, userId, bucket);
        Long count = redisTemplate.execute(INCR_WITH_TTL, List.of(key),
                String.valueOf(60_000L));
        int limit = properties.getCapacity().getUserTurnsPerMinute();
        return count != null && count <= limit;
    }

    /**
     * 租户并发配额：提交时 +1，终态时 -1。
     *
     * <p>并发计数与用户限流不同：它不是固定窗口，而是「当前在途轮次数」，
     * 因此用 INCR / DECR 配合 TTL 兜底（TTL 只作为进程崩溃后的自愈，正常由终态主动减）。
     *
     * @return true=未超配额；false=该租户在途轮次已满
     */
    public boolean acquireTenantSlot(Long tenantId) {
        String key = RedisKeys.tenantConcurrent(tenantId);
        Long count = redisTemplate.opsForValue().increment(key);
        if (count != null && count == 1L) {
            // 首次计数设一个较长兜底 TTL：崩溃后最多 25h 自愈，正常由 release 减到 0 删除
            redisTemplate.expire(key, Duration.ofHours(25));
        }
        int limit = properties.getCapacity().getTenantMaxConcurrentTurns();
        if (count != null && count <= limit) {
            return true;
        }
        // 超配额：把刚加的计数减回去，避免拒绝请求也占用配额
        redisTemplate.opsForValue().decrement(key);
        return false;
    }

    /** 终态释放租户并发槽位。 */
    public void releaseTenantSlot(Long tenantId) {
        String key = RedisKeys.tenantConcurrent(tenantId);
        Long count = redisTemplate.opsForValue().decrement(key);
        if (count != null && count <= 0) {
            redisTemplate.delete(key);
        }
    }
}
