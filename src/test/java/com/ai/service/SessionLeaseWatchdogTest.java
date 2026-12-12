package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.channel.RedisTestSupport;
import com.ai.common.RedisKeys;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 会话租约看门狗单测（2026-12-12 修复 3，真实 Redis 原子语义）。
 *
 * <p>复用 ChannelConnectionLeaseTest 的范式：直连本地 Redis（不 mock），因为续期/失权的
 * 正确性核心在 SET NX + Lua token 校验的原子性，mock 无法验证。判据：
 * <ul>
 *   <li>健康轮次持续续租，存活远超 TTL（{@link #watchdogKeepsLeaseAlive}）；</li>
 *   <li>租约被剥夺后 renew 失败触发 onLeaseLost（{@link #leaseLostTriggersCallback}）；</li>
 *   <li>他人 token 不能续期/释放（{@link #tokenMismatchCannotRenewOrRelease}）。</li>
 * </ul>
 *
 * @author ai-cs-platform
 */
class SessionLeaseWatchdogTest {

    private static final long SESSION_ID = 987654L;
    private static final Duration SHORT_TTL = Duration.ofMillis(1200);

    private StringRedisTemplate template;
    private SessionLease lease;

    @BeforeEach
    void setUp() {
        template = new StringRedisTemplate();
        template.setConnectionFactory(RedisTestSupport.connectionFactory());
        template.afterPropertiesSet();
        lease = new SessionLease(template);
        template.delete(RedisKeys.sessionLease(SESSION_ID));
    }

    @AfterEach
    void tearDown() {
        template.delete(RedisKeys.sessionLease(SESSION_ID));
    }

    @Test
    @DisplayName("健康轮次：看门狗持续续租，存活远超租约 TTL")
    void watchdogKeepsLeaseAlive() throws Exception {
        String token = lease.tryAcquire(SESSION_ID, SHORT_TTL);
        assertNotNull(token);
        // 周期 400ms，TTL 1.2s：持续续期下 2.5s 后仍持锁
        SessionLease.Watchdog watchdog = lease.startWatchdog(
                SESSION_ID, token, SHORT_TTL, 400,
                () -> { throw new AssertionError("健康持锁不应触发失权"); });
        Thread.sleep(2500);
        assertTrue(lease.renew(SESSION_ID, token, SHORT_TTL),
                "健康持锁续期应成功（备实例抢不到）");
        assertNotNull(template.opsForValue().get(RedisKeys.sessionLease(SESSION_ID)));
        watchdog.stop();
    }

    @Test
    @DisplayName("租约被剥夺：renew 触发 onLeaseLost 回调（阻止旧轮提交）")
    void leaseLostTriggersCallback() throws Exception {
        String token = lease.tryAcquire(SESSION_ID, SHORT_TTL);
        assertNotNull(token);
        CountDownLatch lost = new CountDownLatch(1);
        SessionLease.Watchdog watchdog = lease.startWatchdog(
                SESSION_ID, token, SHORT_TTL, 300, lost::countDown);
        // 模拟被另一实例接管：删旧键、写新 token（键值不再匹配本实例 token）
        template.delete(RedisKeys.sessionLease(SESSION_ID));
        template.opsForValue().set(RedisKeys.sessionLease(SESSION_ID), "another-token");
        assertTrue(lost.await(2, TimeUnit.SECONDS), "失权后必须触发 onLeaseLost");
        watchdog.stop();
    }

    @Test
    @DisplayName("token 不匹配：他人不能续期也不能释放")
    void tokenMismatchCannotRenewOrRelease() {
        String token = lease.tryAcquire(SESSION_ID, SHORT_TTL);
        assertNotNull(token);
        assertFalse(lease.renew(SESSION_ID, "fabricated", SHORT_TTL),
                "他人 token 不得续期");
        lease.release(SESSION_ID, "fabricated");
        assertNotNull(template.opsForValue().get(RedisKeys.sessionLease(SESSION_ID)),
                "他人 token 不得删除在持租约");
        lease.release(SESSION_ID, token);
        assertNull(template.opsForValue().get(RedisKeys.sessionLease(SESSION_ID)));
    }

    @Test
    @DisplayName("renew 成功返回 true 并刷新 TTL")
    void renewRefreshesTtl() {
        String token = lease.tryAcquire(SESSION_ID, SHORT_TTL);
        assertNotNull(token);
        assertTrue(lease.renew(SESSION_ID, token, SHORT_TTL));
        Long ttlMs = template.getExpire(RedisKeys.sessionLease(SESSION_ID), TimeUnit.MILLISECONDS);
        assertNotNull(ttlMs);
        assertTrue(ttlMs > 0, "续期后 TTL 必须 > 0");
    }
}
