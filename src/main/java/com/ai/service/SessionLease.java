package com.ai.service;

import com.ai.common.RedisKeys;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 会话租约：保证同一会话同一时刻只有一个轮次执行（tasks 2.3，多实例硬要求）。
 *
 * <p><b>为什么用 Redis 而非 JVM 锁</b>：多 Pod 下同一会话的两个请求可能落到不同实例，
 * synchronized / ReentrantLock 只锁住本进程，拦不住另一个 Pod。租约放 Redis 才能跨实例互斥。
 *
 * <p><b>获取</b>：{@code SET key value NX PX ttl}——原子操作，只有一个实例能成功。
 * value 是随机 token，释放时 Lua 校验 token 一致才删，防止 A 的租约过期后被 B 获取、
 * A 结束时误删 B 的租约（经典分布式锁 bug）。
 *
 * <p><b>TTL 兜底自愈</b>：进程被 kill 时 finally 不会执行，租约靠 TTL 到期自动释放，
 * 不会永久卡死会话（tasks 2.3「TTL 兜底自愈」）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionLease {

    private final StringRedisTemplate redisTemplate;

    /** 释放脚本：仅当 value 等于本实例 token 时才删除（原子校验+删除）。 */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /**
     * 尝试获取会话租约。
     *
     * @param sessionId 会话 ID
     * @param ttl       租约 TTL（来自配置 session-lease-ttl-ms）
     * @return 成功返回持有 token（释放时要用）；失败返回 null（会话正忙）
     */
    public String tryAcquire(long sessionId, Duration ttl) {
        String token = UUID.randomUUID().toString();
        Boolean ok = redisTemplate.opsForValue().setIfAbsent(RedisKeys.sessionLease(sessionId), token, ttl);
        return Boolean.TRUE.equals(ok) ? token : null;
    }

    /**
     * 释放租约：Lua 校验 token 一致后删除，避免误删他人租约。
     *
     * @param sessionId 会话 ID
     * @param token     获取时返回的 token
     */
    public void release(long sessionId, String token) {
        if (token == null) {
            return;
        }
        Long result = redisTemplate.execute(RELEASE_SCRIPT,
                List.of(RedisKeys.sessionLease(sessionId)), token);
        if (result == null || result == 0L) {
            log.warn("会话租约释放未命中（可能已过期或被他人持有）：sessionId={}", sessionId);
        }
    }
}
