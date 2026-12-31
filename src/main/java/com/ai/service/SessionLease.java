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
     * 续期脚本（2026-12-12 修复 3）：仅当 value 仍等于本实例 token 时才刷新 TTL。
     *
     * <p>返回 1=续期成功仍持锁；0=租约已过期被他人持有或已删除（本实例已失权）。
     * 用 Lua 保证「校验 + 续期」原子，避免「校验通过后、续期前」被他人抢走的竞态。
     * 与 {@code ChannelConnectionLease.RENEW_SCRIPT} 同款——这是工程已验证的成熟范式，不自造。
     */
    private static final DefaultRedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('pexpire', KEYS[1], ARGV[2]) "
                    + "else return 0 end",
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

    /** 业务收口前复查租约，避免在看门狗下次轮询前仍向客户端宣称成功。 */
    public void requireOwner(long sessionId, String token) {
        if (token == null || !token.equals(redisTemplate.opsForValue().get(RedisKeys.sessionLease(sessionId)))) {
            throw new com.ai.common.BizException(com.ai.common.ErrorCode.SESSION_BUSY);
        }
    }

    /**
     * 看门狗续期（2026-12-12 修复 3）：Lua 校验 token 一致才刷新 TTL。
     *
     * <p>解决原缺陷：租约固定 60s，超过 60s 的生成若尚未结束，另一实例可重新取锁 →
     * 旧轮仍提交旧状态。看门狗在轮次执行期间持续续期，只要本轮还在跑就不会过期。
     *
     * @param sessionId 会话 ID
     * @param token     获取租约时返回的持有 token
     * @param ttl       续期后的 TTL（与获取时一致）
     * @return true=续期成功仍持锁；false=已失权（过期被抢），上层必须收口本轮
     */
    public boolean renew(long sessionId, String token, Duration ttl) {
        if (token == null) {
            // 防御：从未获取成功，看门狗不会启动
            return false;
        }
        Long result = redisTemplate.execute(RENEW_SCRIPT,
                List.of(RedisKeys.sessionLease(sessionId)), token, String.valueOf(ttl.toMillis()));
        boolean renewed = result != null && result == 1L;
        if (!renewed) {
            log.warn("会话租约续期失败（已失权）：sessionId={}", sessionId);
        }
        return renewed;
    }

    /**
     * 启动看门狗：daemon 线程按周期续期，续期失败触发 onLeaseLost 回调收口本轮。
     *
     * <p>周期建议 TTL/3（intervalMs 由调用方按配置的 renewRatio 算出）：一次失败后仍有约
     * 2/3 TTL 余量，不会因单次 Redis 抖动立即丢锁。首次续期延迟一个周期（获取时 TTL 充足）。
     * 续期异常（Redis 抖动）本轮跳过、下轮重试；只有 renew 明确返回 false（token 失配=被抢）
     * 才判定失权并回调——与 ChannelConnectionLease 完全一致的语义。
     *
     * <p><b>不持锁 sleep</b>：sleep 发生在看门狗自己的线程，不持有任何业务锁，符合工程铁律。
     *
     * @param sessionId   会话 ID
     * @param token       持有 token
     * @param ttl         每次续期的 TTL
     * @param intervalMs  续期周期（毫秒）
     * @param onLeaseLost 失权回调（上层在此把本轮收口为 INTERRUPTED，阻止旧状态提交）
     * @return 看门狗句柄，finally 中 stop() 停止
     */
    @SuppressWarnings("PMD.AvoidManuallyCreateThreadRule")
    public Watchdog startWatchdog(long sessionId, String token, Duration ttl,
                                  long intervalMs, Runnable onLeaseLost) {
        Thread thread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(intervalMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // 正常退出：finally 主动 stop
                    return;
                }
                boolean stillHeld;
                try {
                    stillHeld = renew(sessionId, token, ttl);
                } catch (RuntimeException e) {
                    // Redis 抖动：本轮跳过，TTL 尚有约 2/3 余量可供下轮重试；
                    // 若真被抢走，下轮 renew 会因 token 失配返回 false 走失权路径。
                    log.warn("会话租约看门狗续期异常（下周期重试）：sessionId={}", sessionId, e);
                    continue;
                }
                if (!stillHeld) {
                    onLeaseLost.run(); // 失权：回调收口本轮，看门狗使命完成退出
                    return;
                }
            }
        }, "session-lease-watchdog-" + sessionId);
        // daemon 不阻止 JVM 退出；优雅停机靠 release，崩溃靠 TTL 自愈
        thread.setDaemon(true);
        thread.start();
        return new Watchdog(thread);
    }

    /** 看门狗句柄：持有线程引用，供轮次 finally 中停止续期线程。 */
    public static final class Watchdog {

        private final Thread thread;

        private Watchdog(Thread thread) {
            this.thread = thread;
        }

        /** 停止看门狗：中断续期线程（线程内以 InterruptedException 作正常退出路径）。 */
        public void stop() {
            thread.interrupt();
        }
    }
}
