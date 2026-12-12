package com.ai.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

/** 会话热状态回收的租约寻址和调度单位回归。 */
class AgentStateTtlJobTest {

    /** 普通键和混合分支键必须使用真实会话 ID 查询租约。 */
    @Test
    void resolvesSessionAfterTenantAndUser() throws Exception {
        var method = AgentStateTtlJob.class.getDeclaredMethod("parseSessionId", String.class);
        method.setAccessible(true);
        var job = new AgentStateTtlJob(null, null, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertEquals(631L, method.invoke(job, "1:27/631"));
        assertEquals(631L, method.invoke(job, "1:27/631:mix:ORDER"));
        assertEquals(-1L, method.invoke(job, "malformed"));
    }

    /** 将配置中的 300 解释成 300 秒而非 300 毫秒。 */
    @Test
    void schedulesInSeconds() throws Exception {
        Scheduled scheduled = AgentStateTtlJob.class.getMethod("run").getAnnotation(Scheduled.class);
        assertEquals(TimeUnit.SECONDS, scheduled.timeUnit());
    }
    /** 活跃分支的快照保留；释放主会话租约后，空闲清理移除快照、版本和索引项。 */
    @Test
    void preservesLiveBranchAndCleansIdleIndex() throws Exception {
        long sessionId = System.nanoTime() & Long.MAX_VALUE;
        String slot = "aics:agent:session:1:ttl-test/" + sessionId + ":mix:ORDER";
        String state = slot + ":agent_state";
        String version = state + ":ver";
        String index = slot + ":_keys";
        String lease = com.ai.common.RedisKeys.sessionLease(sessionId);
        String address = System.getenv().getOrDefault("AICS_TEST_REDIS", "127.0.0.1:6379");
        var job = new AgentStateTtlJob(null, null, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        var expire = AgentStateTtlJob.class.getDeclaredMethod("expireIfIdle", redis.clients.jedis.JedisPooled.class,
                String.class, long.class);
        expire.setAccessible(true);
        try (var jedis = new redis.clients.jedis.JedisPooled("redis://" + address)) {
            try {
                jedis.set(state, "{}");
                jedis.set(version, "1");
                jedis.sadd(index, "agent_state", "another_state");
                jedis.setex(lease, 30, "active");
                expire.invoke(job, jedis, state, 0L);
                assertEquals(true, jedis.exists(state));
                jedis.del(lease);
                expire.invoke(job, jedis, state, 0L);
                assertEquals(false, jedis.exists(state));
                assertEquals(false, jedis.exists(version));
                assertEquals(java.util.Set.of("another_state"), jedis.smembers(index));
            } finally {
                jedis.del(state, version, index, lease);
            }
        }
    }

}
