package com.ai.agent.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.resps.ScanResult;

/**
 * 会话状态空闲 TTL 清理任务（2026-12-12 修复 4）。
 *
 * <p><b>问题</b>：短期会话状态只存在 Redis（{@code aics:agent:session:*}），没有应用级过期——
 * 工程的 24h/2h TTL 分别属于摘要失败计数与取消标志/账本，与会话状态无关。长期运行下
 * 僵尸会话键持续占用内存。
 *
 * <p><b>本任务</b>定期用 SCAN 扫 agent_state 主 key，按 {@code OBJECT IDLETIME} 判断空闲时长，
 * 超过配置阈值（默认 48h）且<b>无会话租约持有</b>时删除主 key 与版本 key。只清 Redis 热状态，
 * MySQL {@code turn} 事实源不动——配合 {@link ContextRecoveryMiddleware}，用户下次提问会从
 * 成功轮次冷启动重建上下文，不丢记忆。
 *
 * <p><b>多实例铁律</b>：扫描用 Redis 分布式锁（SET NX PX + Lua token 释放，复用
 * {@code MemoryCompensationJob} 的成熟范式），多 Pod 只有一个执行扫描；删 key 前用 Lua
 * 原子校验租约不存在且 IDLETIME 仍达阈值，防扫描期间会话重新激活。
 *
 * <p>只从当前会话的 {@code _keys} 集合移除 {@code agent_state}，保留其他状态的索引项。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class AgentStateTtlJob {
    private static final String LOCKED = "OK";

    /** 分布式锁 key：多 Pod 单执行扫描，TTL 兜底自愈。 */
    private static final String LOCK_KEY = RedisKeys.PREFIX + "agent:session:ttl:lock";
    /** 会话状态键前缀（与 RedisAgentStateStore.builder().keyPrefix 一致）。 */
    private static final String STATE_PREFIX = LeaseFencedStateStore.KEY_PREFIX;
    /** 主状态 key 后缀（SCAN 匹配此后缀，排除 :ver 与 _keys）。 */
    private static final String STATE_SUFFIX = ":agent_state";
    /** SCAN 每批数量：有界，避免单次扫描阻塞 Redis。 */
    private static final int SCAN_COUNT = 200;

    /** 删除脚本：再次校验 IDLETIME 仍超阈值才删主 key + 版本 key（Lua 原子，防误删被重新激活的会话）。 */
    private static final String DELETE_IF_IDLE_LUA =
            "if redis.call('exists', KEYS[1]) == 0 then return 0 end "
            + "if redis.call('exists', KEYS[3]) == 1 then return -1 end "
            + "local idle = redis.call('object', 'idletime', KEYS[1]) "
            + "if idle < tonumber(ARGV[1]) then return 0 end "
            + "redis.call('srem', KEYS[4], 'agent_state') "
            + "redis.call('del', KEYS[1]) "
            + "redis.call('del', KEYS[2]) "
            + "return 1";

    /** 释放锁脚本：token 一致才删（防误删他人锁）。 */
    private static final String RELEASE_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";

    private final AiCsProperties properties;
    private final RedisProperties redisProperties;
    private final MeterRegistry meterRegistry;
    private final Counter deletedCounter;
    private final Counter skippedCounter;
    private volatile JedisPooled jedis;

    public AgentStateTtlJob(AiCsProperties properties, RedisProperties redisProperties,
                            MeterRegistry meterRegistry) {
        this.properties = properties;
        this.redisProperties = redisProperties;
        this.meterRegistry = meterRegistry;
        this.deletedCounter = meterRegistry.counter("aics.context.ttl.deleted");
        this.skippedCounter = meterRegistry.counter("aics.context.ttl.skipped");
    }

    /**
     * 定时清理（周期走配置 ai.cs.context.ttl-scan-interval-seconds，默认 5 分钟）。
     *
     * <p>流程：取分布式锁 → SCAN agent_state 主 key → 逐个判 IDLETIME 与租约 → Lua 校验后删除
     * → finally 释放锁。任何异常只 WARN，不影响主链；锁竞争失败直接让行。
     */
    @Scheduled(initialDelay = 30, timeUnit = TimeUnit.SECONDS,
            fixedDelayString = "${ai.cs.context.ttl-scan-interval-seconds:300}")
    public void run() {
        // 原 Redis 由普通实例负责全局回收，评测实例不参与跨租户清理。
        if (properties.getEvaluation().isEnabled()) {
            return;
        }
        JedisPooled pool = jedis();
        String token = UUID.randomUUID().toString();
        long lockTtlMs = Math.max(properties.getContext().getTtlScanIntervalSeconds() * 2000L, 60_000L);
        // SET NX PX 原子加锁：返回 LOCKED 表示拿到锁，null 表示已被其他实例持有
        String acquired;
        try {
            acquired = pool.set(LOCK_KEY, token, SetParams.setParams().nx().px(lockTtlMs));
        } catch (redis.clients.jedis.exceptions.JedisException unavailable) {
            skippedCounter.increment();
            log.warn("会话状态清理未取得租约，本轮跳过 type={}", unavailable.getClass().getSimpleName());
            return;
        }
        if (!LOCKED.equals(acquired)) {
            return; // 另一实例正在扫描，让行
        }
        try {
            scanAndExpire(pool);
        } catch (Exception e) {
            log.warn("会话状态空闲清理异常（不影响主链）：{}", e.getClass().getSimpleName());
        } finally {
            // token 一致才释放，避免误删已被其他实例接管（锁过期后）的新锁
            try {
                pool.eval(RELEASE_LUA, List.of(LOCK_KEY), List.of(token));
            } catch (redis.clients.jedis.exceptions.JedisException unavailable) {
                log.warn("会话清理锁释放未确认，等待租约到期 type={}", unavailable.getClass().getSimpleName());
            }
        }
    }

    /**
     * SCAN 全库 agent_state 主 key，逐个判断空闲与租约后删除。
     *
     * <p>SCAN 用游标分批（COUNT=200），不一次性 KEYS 全库（生产大库 KEYS 会阻塞 Redis）。
     * sessionId 从 key 里提取数字段用于租约检查——混合分支键（如 "503:mix:WEATHER"）取冒号前段。
     */
    private void scanAndExpire(JedisPooled pool) {
        long idleThresholdSec = properties.getContext().getAgentStateIdleTtlHours() * 3600L;
        String cursor = "0";
        do {
            ScanResult<String> result = pool.scan(cursor,
                    new ScanParams().match(STATE_PREFIX + "*" + STATE_SUFFIX).count(SCAN_COUNT));
            for (String key : result.getResult()) {
                expireIfIdle(pool, key, idleThresholdSec);
            }
            cursor = result.getCursor();
        } while (!"0".equals(cursor));
    }

    /**
     * 先过滤未闲置的快照，再在同一个 Lua 操作中校验租约和闲置时间并删除。
     */
    private void expireIfIdle(JedisPooled pool, String key, long idleThresholdSec) {
        try {
            Long idle = pool.objectIdletime(key);
            if (idle == null || idle < idleThresholdSec) {
                return; // 仍活跃，跳过
            }
            String sessionPart = key.substring(STATE_PREFIX.length(),
                    key.length() - STATE_SUFFIX.length());
            long sessionId = parseSessionId(sessionPart);
            if (sessionId <= 0) {
                // 无法确定真实会话时保守跳过，不能在未知租约归属时删除。
                skippedCounter.increment();
                return;
            }
            // 在同一脚本内校验租约与空闲时长，并移除 SDK 索引项；不影响同槽内其他状态。
            String indexKey = key.substring(0, key.length() - STATE_SUFFIX.length()) + ":_keys";
            long deleted = (Long) pool.eval(DELETE_IF_IDLE_LUA,
                    List.of(key, key + ":ver", RedisKeys.sessionLease(sessionId), indexKey),
                    List.of(String.valueOf(idleThresholdSec)));
            if (deleted == -1L) {
                skippedCounter.increment();
            } else if (deleted == 1L) {
                deletedCounter.increment();
                log.info("会话状态空闲清理：删除 zombie 会话状态 key={}", key);
            }
        } catch (Exception e) {
            // 单 key 失败不影响整批扫描
            log.warn("单个会话状态清理失败：key={} err={}", key, e.getClass().getSimpleName());
        }
    }

    /** 从会话键（可能含 ":mix:XXX" 分支后缀）提取数字主键；取不到返回 -1。 */
    private long parseSessionId(String sessionPart) {
        int slash = sessionPart.lastIndexOf('/');
        if (slash < 0) {
            return -1L;
        }
        // SDK 槽位 tenant:user/session:mix:TAG：先跨过身份段，后剥离混合路由后缀。
        String session = sessionPart.substring(slash + 1);
        int route = session.indexOf(':');
        String numeric = route < 0 ? session : session.substring(0, route);
        try {
            return Long.parseLong(numeric);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** Jedis 池懒初始化：Redis 地址取 Spring Boot 配置，与 RedisAgentStateStore 同源。 */
    private JedisPooled jedis() {
        if (jedis == null) {
            synchronized (this) {
                if (jedis == null) {
                    JedisPooled candidate = new JedisPooled("redis://"
                            + redisProperties.getHost() + ":" + redisProperties.getPort());
                    // 与 Agent 同样先验证旧连接，配置完成后再发布到其他线程。
                    candidate.getPool().setTestOnBorrow(true);
                    jedis = candidate;
                }
            }
        }
        return jedis;
    }
}
