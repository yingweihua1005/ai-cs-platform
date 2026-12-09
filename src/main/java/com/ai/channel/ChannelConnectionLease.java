package com.ai.channel;

import com.ai.common.RedisKeys;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 企微长连接分布式选主租约（tasks 7.1，design.md §4.7）。
 *
 * <p><b>为什么不用 {@code SessionLease}</b>：SessionLease 是「一轮对话」级别的短租约——
 * 获取、执行、终态释放，生命周期秒级且无续期需求。本类是「连接持有权」级别的长租约：
 * 官方约束同一机器人同时只能保持一条有效长连接，多 Pod 各自建连会互相踢抢导致渠道不可用，
 * 因此必须让同一时刻只有一个实例持租约建连（主实例），其余实例待命不建连。
 *
 * <p><b>三件套语义</b>（tasks 7.1 判据）：
 * <ul>
 *   <li><b>SET NX PX 获取</b>：原子操作，双实例同时启动只有一个成功，另一个不建连；</li>
 *   <li><b>看门狗续期</b>：主实例后台线程按固定周期续期（Lua 校验 token 一致才续）。
 *       TTL 短（秒级）保证主实例被 kill 后租约快速过期、备实例可尽快接管；
 *       续期失败（过期被抢）立即回调 {@code onLeaseLost}，上层必须断开 WebSocket
 *       防止「双主」——两个实例都认为自己是主会导致连接互踢、消息双发；</li>
 *   <li><b>主动释放</b>：优雅停机时 Lua 校验 token 一致才删除，备实例立即接管
 *       （不必等 TTL 过期，design.md §7 停机流程）。</li>
 * </ul>
 *
 * <p><b>token 防误删</b>：与 SessionLease 同理，value 是随机 token。释放/续期都先校验
 * 「键里的值 == 本实例 token」——A 的租约过期后被 B 抢走后，A 不能删/续 B 的租约。
 *
 * <p><b>接管语义</b>：本类只负责租约互斥，不负责建连时机。上层
 * （{@code WecomConnectionManager}）轮询 {@link #tryAcquire}，失败即视为待命实例
 * （不建连）；成功即成为主实例（建连）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class ChannelConnectionLease {

    /**
     * 续期脚本：仅当键值仍等于本实例 token 时才刷新 TTL（原子校验+续期）。
     *
     * <p>返回 1 = 续期成功（仍是主）；返回 0 = 租约已过期且被他人持有或已被删，
     * 本实例已失去主身份，上层必须断连。用 Lua 保证「校验 + 续期」原子性，
     * 避免「校验通过后、续期前」被他人抢走的竞态窗口。
     */
    private static final DefaultRedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('pexpire', KEYS[1], ARGV[2]) "
                    + "else return 0 end",
            Long.class);

    /**
     * 释放脚本：仅当键值等于本实例 token 时才删除。
     *
     * <p>优雅停机场景：主动删除让备实例立即接管（不必等 TTL）。
     * 若租约已过期被备实例抢走，删除返回 0，不动他人租约。
     */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) "
                    + "else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    public ChannelConnectionLease(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 尝试获取指定机器人的连接持有权（选主）。
     *
     * <p>双实例同时调用时，Redis SET NX 保证只有一个返回非 null token。
     *
     * @param botId 机器人 ID（租约键的一部分，不同机器人互不影响）
     * @param ttl   租约 TTL。必须显著小于看门狗续期周期 × 容忍次数，保证故障实例
     *              的租约能在接管窗口内过期
     * @return 成功返回持有 token（续期/释放时必须携带）；失败返回 null（他人是主，本实例待命）
     */
    public String tryAcquire(String botId, Duration ttl) {
        // 每次获取生成新 token：即使同一实例重启后重试，token 也不同，
        // 不会误续/误删上一生命周期遗留的同键租约
        String token = UUID.randomUUID().toString();
        Boolean ok = redisTemplate.opsForValue()
                .setIfAbsent(RedisKeys.channelConnLease(botId), token, ttl);
        if (!Boolean.TRUE.equals(ok)) {
            // 获取失败：键已被其他实例持有（它是主），本实例保持待命
            return null;
        }
        log.info("企微连接租约获取成功：botId={} token={} ttl={}ms", botId, token, ttl.toMillis());
        return token;
    }

    /**
     * 看门狗续期：Lua 校验 token 一致才刷新 TTL。
     *
     * <p>在什么时机被调：主实例的后台看门狗线程按固定周期（约 TTL/3）调用。
     * 返回 false 有两种成因：① 本实例被 kill 前租约已过期（此时回调也不会执行，
     * 无所谓）；② Redis 侧异常恢复后键已被备实例抢走——此时必须返回 false 让上层
     * 断连退位，绝不允许「没有租约还继续推消息」的双主状态。
     *
     * @param botId 机器人 ID
     * @param token 获取租约时返回的 token
     * @param ttl   续期后的 TTL（与获取时一致）
     * @return true=续期成功仍为主；false=已失去主身份，上层必须断连并停止续期
     */
    public boolean renew(String botId, String token, Duration ttl) {
        if (token == null) {
            // 无 token 说明从未获取成功（理论上看门狗不会启动），防御性返回失败
            return false;
        }
        Long result = redisTemplate.execute(RENEW_SCRIPT,
                List.of(RedisKeys.channelConnLease(botId)), token, String.valueOf(ttl.toMillis()));
        boolean renewed = result != null && result == 1L;
        if (!renewed) {
            // 关键告警：失去主身份。上层回调 onLeaseLost 必须断开 WebSocket，
            // 否则会出现两个实例同时认为自己持连接的双主状态
            log.warn("企微连接租约续期失败（已失去主身份）：botId={} token={}", botId, token);
        }
        return renewed;
    }

    /**
     * 主动释放租约（优雅停机用）：Lua 校验 token 一致才删除。
     *
     * <p>删除成功后备实例可在下次轮询立即接管，不必等 TTL 过期——这是 design.md §7
     * 停机流程「主动释放会话租约与企微连接租约」的实现。token 不一致或键已不存在
     * 时不做任何事（可能已过期被抢，误删会打断新主的连接）。
     *
     * @param botId 机器人 ID
     * @param token 获取租约时返回的 token；null 表示从未持有，直接跳过
     */
    public void release(String botId, String token) {
        if (token == null) {
            return;
        }
        Long result = redisTemplate.execute(RELEASE_SCRIPT,
                List.of(RedisKeys.channelConnLease(botId)), token);
        if (result != null && result == 1L) {
            log.info("企微连接租约已主动释放：botId={}", botId);
        } else {
            // 释放未命中：租约已过期或已被备实例接管，此时无动作是正确行为
            log.warn("企微连接租约释放未命中（可能已过期或被接管）：botId={} token={}", botId, token);
        }
    }

    /**
     * 启动看门狗：周期性续期，续期失败触发 onLeaseLost 回调。
     *
     * <p>看门狗线程是 daemon 线程：不阻止 JVM 退出（优雅停机靠 release 主动删除，
     * 非优雅停机靠 TTL 过期自愈）。首次续期延迟一个周期——获取成功后 TTL 尚充足。
     * 续期失败后看门狗自动退出（不再续一个已失效的租约），上层收到 onLeaseLost
     * 后负责断连与状态复位。
     *
     * @param botId       机器人 ID
     * @param token       获取租约时返回的 token
     * @param ttl         每次续期的 TTL
     * @param intervalMs  续期周期（毫秒），建议 ttl/3：一次失败后仍有约 2/3 TTL
     *                    供重试与接管，不会因单次 Redis 抖动立即丢主
     * @param onLeaseLost 失去主身份时的回调（上层在此断开 WebSocket）；可能在看门狗线程执行
     * @return 看门狗对象，测试与优雅停机时可调用 {@link Watchdog#stop()} 停止
     */
    @SuppressWarnings("PMD.AvoidManuallyCreateThreadRule")
    public Watchdog startWatchdog(String botId, String token, Duration ttl,
                                  long intervalMs, Runnable onLeaseLost) {
        // daemon=true：看门狗不阻止 JVM 退出；优雅停机靠 release，崩溃靠 TTL 自愈
        Thread thread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    // 周期起点先 sleep：获取成功后 TTL 尚充足，无需立即续
                    Thread.sleep(intervalMs);
                } catch (InterruptedException e) {
                    // 优雅停机中断看门狗：正常退出路径，恢复中断位并结束
                    Thread.currentThread().interrupt();
                    return;
                }
                boolean stillPrimary;
                try {
                    stillPrimary = renew(botId, token, ttl);
                } catch (RuntimeException e) {
                    // Redis 抖动等运行期异常：本轮续期失败不代表立即丢主
                    // （TTL 还有约 2/3 余量），continue 进下个周期重试；
                    // 若 TTL 耗尽被备实例抢走，下轮 renew 会返回 false 走丢主路径
                    log.warn("企微连接租约看门狗续期异常（下周期重试）：botId={}", botId, e);
                    continue;
                }
                if (!stillPrimary) {
                    // 失去主身份：回调上层断连，看门狗完成使命退出
                    onLeaseLost.run();
                    return;
                }
            }
        }, "wecom-lease-watchdog-" + botId);
        thread.setDaemon(true);
        thread.start();
        return new Watchdog(thread);
    }

    /**
     * 看门狗句柄：持有线程引用，供上层优雅停机时中断续期线程。
     */
    public static final class Watchdog {

        private final Thread thread;

        private Watchdog(Thread thread) {
            this.thread = thread;
        }

        /**
         * 停止看门狗：中断续期线程（线程内以 InterruptedException 作为正常退出路径）。
         */
        public void stop() {
            thread.interrupt();
        }
    }
}
