package com.ai.agent.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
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
 * 再校验一次 IDLETIME 仍超阈值（防扫描期间会话被重新激活而误删活跃会话）。
 *
 * <p><b>为什么保留 _keys 索引</b>：{@code _keys} 是 SDK 维护的 per-user session 索引 Set，
 * 删单个 session 时若整体删除会破坏该用户其他会话。这里只删 agent_state 与 :ver，
 * 索引残留项被 SDK get 到空 state 后自然走冷启动恢复（修复 2），语义自洽且不动 SDK 内部结构。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class AgentStateTtlJob {

    /** 分布式锁 key：多 Pod 单执行扫描，TTL 兜底自愈。 */
    private static final String LOCK_KEY = RedisKeys.PREFIX + "agent:session:ttl:lock";
    /** 会话状态键前缀（与 RedisAgentStateStore.builder().keyPrefix 一致）。 */
    private static final String STATE_PREFIX = "aics:agent:session:";
    /** 主状态 key 后缀（SCAN 匹配此后缀，排除 :ver 与 _keys）。 */
    private static final String STATE_SUFFIX = ":agent_state";
    /** SCAN 每批数量：有界，避免单次扫描阻塞 Redis。 */
    private static final int SCAN_COUNT = 200;

    /** 删除脚本：再次校验 IDLETIME 仍超阈值才删主 key + 版本 key（Lua 原子，防误删被重新激活的会话）。 */
    private static final String DELETE_IF_IDLE_LUA =
            "if redis.call('exists', KEYS[1]) == 0 then return 0 end "
            + "local idle = redis.call('object', 'idletime', KEYS[1]) "
            + "if idle < tonumber(ARGV[1]) then return 0 end "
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
    @Scheduled(initialDelayString = "30000",
            fixedDelayString = "${ai.cs.context.ttl-scan-interval-seconds:300000}")
    public void run() {
        JedisPooled pool = jedis();
        String token = UUID.randomUUID().toString();
        long lockTtlMs = Math.max(properties.getContext().getTtlScanIntervalSeconds() * 2000L, 60_000L);
        // SET NX PX 原子加锁：返回 "OK" 表示拿到锁，null 表示已被其他实例持有
        String acquired = pool.set(LOCK_KEY, token, SetParams.setParams().nx().px(lockTtlMs));
        if (!"OK".equals(acquired)) {
            return; // 另一实例正在扫描，让行
        }
        try {
            scanAndExpire(pool);
        } catch (Exception e) {
            log.warn("会话状态空闲清理异常（不影响主链）：{}", e.getClass().getSimpleName());
        } finally {
            // token 一致才释放，避免误删已被其他实例接管（锁过期后）的新锁
            pool.eval(RELEASE_LUA, List.of(LOCK_KEY), List.of(token));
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
     * 判断单个会话状态 key 是否可清理：先看 IDLETIME，再查有无租约持有，最后 Lua 二次校验后删。
     *
     * <p>顺序很重要：IDLETIME 与租约检查都是只读快检，先做可过滤掉绝大多数活跃会话；
     * 只有都通过才走 Lua 删除（Lua 里第三次校验 IDLETIME 防扫描期间被重新激活）。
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
            if (sessionId > 0 && Boolean.TRUE.equals(pool.exists(RedisKeys.sessionLease(sessionId)))) {
                skippedCounter.increment(); // 租约持有中（轮次执行中）：绝不删活跃会话
                return;
            }
            // key 本身以 ":agent_state" 结尾，版本 key 是 ":agent_state:ver"
            String versionKey = key + ":ver";
            // eval 返回 Object（Lua 数字在 jedis 6 里是 Long），显式判类型避免强转 ClassCast
            Object deleted = pool.eval(DELETE_IF_IDLE_LUA, List.of(key, versionKey),
                    List.of(String.valueOf(idleThresholdSec)));
            if (deleted instanceof Long n && n == 1L) {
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
        String numeric = sessionPart.contains(":")
                ? sessionPart.substring(0, sessionPart.indexOf(':')) : sessionPart;
        // 键形如 "1:1/632"：取最后一段数字（真正的 sessionId）
        int slash = numeric.lastIndexOf('/');
        if (slash >= 0) {
            numeric = numeric.substring(slash + 1);
        }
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
                    jedis = new JedisPooled("redis://"
                            + redisProperties.getHost() + ":" + redisProperties.getPort());
                }
            }
        }
        return jedis;
    }
}
