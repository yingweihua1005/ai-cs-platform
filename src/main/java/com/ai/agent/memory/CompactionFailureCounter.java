package com.ai.agent.memory;

import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import redis.clients.jedis.JedisPooled;

/**
 * 压缩连续失败计数器（Redis 共享，多实例语义）。
 *
 * <p>用途：4.2 收益守卫的「连续失败熔断」（G3）。压缩失败/被守卫拒绝时 +1，成功时清零；
 * 达到阈值后本会话暂停自动压缩，直到 TTL 过期。对话主链不因此中断。
 *
 * <p><b>为什么放 Redis 而不是 JVM 内存</b>（CONSTITUTION §5 / 用户全局规则）：多 Pod 部署下，
 * 失败计数必须跨实例一致——7070 失败 1 次 + 7071 失败 1 次必须等于 2。用进程内
 * {@code AtomicInteger} 会导致每个 Pod 各记各的，熔断永远到不了阈值，属于典型多实例违规。
 * 这里用 Redis {@code INCR}（原子）+ {@code EXPIRE}（TTL），天然共享。
 *
 * <p>key 设计：{@code aics:agent:compaction:fail:{tenant}:{userId}:{sessionId}}；
 * 成功时 {@code DEL}，失败时 {@code INCR} 且首次失败设置 TTL。TTL 是兜底——即使一直失败，
 * 计数也会在 24h 后自动清零，避免永久熔断需要人工干预。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class CompactionFailureCounter {

    private static final String KEY_PREFIX = "aics:agent:compaction:fail:";
    /** 加一及补设 TTL 一起执行，也修复旧版本遗留的无期限键。 */
    private static final String INCREMENT_WITH_TTL = """
            local count = redis.call('INCR', KEYS[1])
            if redis.call('TTL', KEYS[1]) == -1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """;

    /**
     * 失败 +1（原子）。返回加一后的连续失败次数。首次失败时设置 TTL 兜底。
     */
    public long increment(JedisPooled jedis, String tenantId, String userId, String sessionId,
                          Duration ttl) {
        String key = key(tenantId, userId, sessionId);
        try {
            return (Long) jedis.eval(INCREMENT_WITH_TTL, java.util.List.of(key),
                    java.util.List.of(Long.toString(Math.max(1L, ttl.toSeconds()))));
        } catch (Exception e) {
            // Redis 故障不能阻断对话主链：计数失败时按「未熔断」处理，让压缩照常尝试。
            log.warn("压缩失败计数 INCR 异常（按未熔断继续）：{}", e.getClass().getSimpleName());
            return 0L;
        }
    }

    /** 读取当前连续失败次数。 */
    public long get(JedisPooled jedis, String tenantId, String userId, String sessionId) {
        String key = key(tenantId, userId, sessionId);
        try {
            String v = jedis.get(key);
            return v == null ? 0L : Long.parseLong(v);
        } catch (Exception e) {
            log.warn("压缩失败计数 GET 异常（按未熔断继续）：{}", e.getClass().getSimpleName());
            return 0L;
        }
    }

    /** 压缩成功后清零（DEL），下次失败重新从 1 计。 */
    public void reset(JedisPooled jedis, String tenantId, String userId, String sessionId) {
        try {
            jedis.del(key(tenantId, userId, sessionId));
        } catch (Exception e) {
            log.warn("压缩失败计数 DEL 异常（忽略）：{}", e.getClass().getSimpleName());
        }
    }

    /** 拼 Redis 失败计数 key：租户:用户:会话 三段，保证同一会话跨 Pod 读写同一计数。 */
    private static String key(String tenantId, String userId, String sessionId) {
        return KEY_PREFIX + tenantId + ":" + userId + ":" + sessionId;
    }
}
