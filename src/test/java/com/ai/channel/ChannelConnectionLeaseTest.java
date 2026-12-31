package com.ai.channel;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.ai.common.RedisKeys;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * ChannelConnectionLease 真实 Redis 单测（tasks 7.1 判据全覆盖）。
 *
 * <p>判据映射：
 * <ul>
 *   <li>「双实例同时启动只有一个建连」→ {@link #doubleInstanceConcurrentAcquireOnlyOneWins}；
 *       用两个独立 template 实例模拟两个 Pod，并发抢同一个 botId 键；</li>
 *   <li>「待命实例不建连」→ 同上：失败方返回 null，上层据此不建连；</li>
 *   <li>「主实例释放后备实例可接管」→ {@link #releaseAllowsStandbyToTakeOver}；</li>
 *   <li>「主实例 kill 后 TTL 过期备实例接管」→ {@link #ttlExpiryAllowsStandbyToTakeOver}（真实等待 TTL 过期）；</li>
 *   <li>「失去主身份必须能被感知」→ {@link #renewFailsAfterTtlExpiryTriggersLeaseLost}（看门狗真实运行）。</li>
 * </ul>
 *
 * <p>为什么直连真实 Redis 而不是 mock：租约的正确性核心在 Redis 原子语义
 * （SET NX / Lua 校验），mock 无法验证真原子性——mock 测试只是「代码调用过这些方法」，
 * 不是「互斥真的成立」。本地 127.0.0.1:6379 与运行环境同构。
 *
 * @author ai-cs-platform
 */
class ChannelConnectionLeaseTest {

    /** 测试用 botId：带前缀避免与真实环境或其他测试的键冲突。 */
    private static final String BOT_ID = "test-bot-lease";

    /** 极短 TTL：让 TTL 过期场景能在秒级真实发生，而不是等真实 30s。 */
    private static final Duration SHORT_TTL = Duration.ofMillis(1200);

    private StringRedisTemplate templateA;
    private StringRedisTemplate templateB;
    private ChannelConnectionLease leaseA;
    private ChannelConnectionLease leaseB;

    /**
     * 建两个独立的 template/lease 实例模拟两个 Pod。
     *
     * <p>模板用真实连接工厂直连本地 Redis；两个实例共享同一 Redis 服务端，
     * 才能验证跨实例互斥（同 JVM 内两个客户端连接在 Redis 侧就是两个独立客户端）。
     */
    @BeforeEach
    void setUp() {
        templateA = new StringRedisTemplate();
        templateA.setConnectionFactory(RedisTestSupport.connectionFactory());
        templateA.afterPropertiesSet();
        templateB = new StringRedisTemplate();
        templateB.setConnectionFactory(RedisTestSupport.connectionFactory());
        templateB.afterPropertiesSet();
        leaseA = new ChannelConnectionLease(templateA);
        leaseB = new ChannelConnectionLease(templateB);
        // 清场：防止上次运行残留租约导致本测试直接失败
        templateA.delete(RedisKeys.channelConnLease(BOT_ID));
    }

    /** 每个用例后清理测试键，不给环境留垃圾。 */
    @AfterEach
    void tearDown() {
        templateA.delete(RedisKeys.channelConnLease(BOT_ID));
    }

    @Test
    void doubleInstanceConcurrentAcquireOnlyOneWins() throws Exception {
        // 模拟双实例同时启动：两个线程同时抢同一个 botId 的租约
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicBoolean aWon = new AtomicBoolean(false);
        AtomicBoolean bWon = new AtomicBoolean(false);

        Runnable acquireA = () -> {
            try {
                start.await();
                if (leaseA.tryAcquire(BOT_ID, SHORT_TTL) != null) {
                    aWon.set(true);
                }
                done.countDown();
            } catch (InterruptedException e) {
                fail("interrupted");
            }
        };
        Runnable acquireB = () -> {
            try {
                start.await();
                if (leaseB.tryAcquire(BOT_ID, SHORT_TTL) != null) {
                    bWon.set(true);
                }
                done.countDown();
            } catch (InterruptedException e) {
                fail("interrupted");
            }
        };
        new Thread(acquireA).start();
        new Thread(acquireB).start();
        start.countDown();
        // SHORT_TTL=1.2s，两个线程并发 SET NX 应在毫秒级完成，5s 超时足够宽
        assertTrue(done.await(5, TimeUnit.SECONDS), "两个获取都应在超时前完成");

        // 判据：只有一个赢，另一个待命（返回 null → 上层不建连）
        int wins = (aWon.get() ? 1 : 0) + (bWon.get() ? 1 : 0);
        assertEquals(1, wins, "双实例并发抢租约必须恰好一个成功");
    }

    @Test
    void releaseAllowsStandbyToTakeOver() {
        // 主实例获取成功
        String tokenA = leaseA.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenA, "首获取应成功");
        // 待命实例此时获取失败（判据：待命实例不建连）
        assertNull(leaseB.tryAcquire(BOT_ID, SHORT_TTL), "主实例持有期间待命实例必须失败");

        // 主实例主动释放（优雅停机）
        leaseA.release(BOT_ID, tokenA);

        // 判据：释放后备实例立即接管成功，不必等 TTL
        String tokenB = leaseB.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenB, "主实例释放后备实例必须能接管");
        assertNotEquals(tokenA, tokenB, "接管后的 token 必须是新 token（防误删旧主残留逻辑）");
    }

    @Test
    void ttlExpiryAllowsStandbyToTakeOver() throws Exception {
        // 模拟主实例被 kill：拿到 token 后不再续期、不释放，纯等 TTL 过期
        String tokenA = leaseA.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenA);
        assertNull(leaseB.tryAcquire(BOT_ID, SHORT_TTL));

        // SHORT_TTL=1.2s：等 1.5s 后键必然过期（真实 TTL 语义，非模拟）
        Thread.sleep(SHORT_TTL.toMillis() + 300);

        // 判据：主实例「死亡」（未释放）后备实例靠 TTL 过期接管
        String tokenB = leaseB.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenB, "TTL 过期后备实例必须能接管（kill 自愈）");
    }

    @Test
    void renewFailsAfterTtlExpiryTriggersLeaseLost() throws Exception {
        // 主实例获取并启动看门狗（周期 400ms，TTL 1.2s）
        String tokenA = leaseA.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenA);
        CountDownLatch lost = new CountDownLatch(1);
        ChannelConnectionLease.Watchdog watchdog = leaseA.startWatchdog(
                BOT_ID, tokenA, SHORT_TTL, 400,
                lost::countDown);

        // 立即释放租约（模拟「主身份被外部剥夺」——实际生产是过期被备实例抢走，
        // 此处用 release 制造同等的键值不符状态，验证 renew 的 fail-closed 语义）
        leaseA.release(BOT_ID, tokenA);
        // 备实例接管，键值变为 tokenB——A 的 token 永远不再匹配
        String tokenB = leaseB.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenB);

        // 判据：看门狗在下一周期续期失败，触发 onLeaseLost（上层断连依据）
        // 等待时间 = 续期周期 400ms × 3 余量
        assertTrue(lost.await(2, TimeUnit.SECONDS),
                "失去主身份后看门狗必须触发 onLeaseLost 回调");
        watchdog.stop();
    }

    @Test
    void renewKeepsLeaseAliveForHealthyPrimary() throws Exception {
        // TTL 1.2s、续期周期 400ms：健康主实例持续续期，存活时间远超 TTL
        String tokenA = leaseA.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenA);
        // 回调运行在独立线程，断言必须回到测试线程；删除测试键前先关闭续期。
        AtomicBoolean lost = new AtomicBoolean();
        var watchdog = leaseA.startWatchdog(BOT_ID, tokenA, SHORT_TTL, 400, () -> lost.set(true));
        try {
            Thread.sleep(2500);
            assertNull(leaseB.tryAcquire(BOT_ID, SHORT_TTL),
                    "健康主实例持续续期期间备实例必须抢不到租约");
            assertFalse(lost.get(), "健康主不应失去租约");
        } finally {
            watchdog.stop();
        }
    }

    @Test
    void tokenMismatchCannotDeleteOthersLease() {
        // A 持有租约
        String tokenA = leaseA.tryAcquire(BOT_ID, SHORT_TTL);
        assertNotNull(tokenA);
        // B 用自己的（不存在的）token 尝试释放：不得删除 A 的租约
        leaseB.release(BOT_ID, "fabricated-token");
        // A 的租约必须仍然有效：B 的再次获取仍失败
        assertNull(leaseB.tryAcquire(BOT_ID, SHORT_TTL),
                "他人 token 不得删除在持租约（防误删）");
        // 清理：用正确的 token 释放，不给 @AfterEach 留额外负担
        leaseA.release(BOT_ID, tokenA);
    }

    private static void assertEquals(int expected, int actual, String message) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual, message);
    }
}
