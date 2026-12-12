package com.ai.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPooled;

/** 通过真实 Redis 验证压缩熔断计数的期限。 */
class CompactionFailureCounterTest {

    /** 已存在且没有期限的旧计数，下一次累加后必须能自行到期。 */
    @Test
    void repairsExistingCounterWithoutExpiry() {
        String session = UUID.randomUUID().toString();
        String key = "aics:agent:compaction:fail:1:counter-test:" + session;
        String address = System.getenv().getOrDefault("AICS_TEST_REDIS", "127.0.0.1:6379");
        try (var jedis = new JedisPooled("redis://" + address)) {
            try {
                jedis.set(key, "1");
                var counter = new CompactionFailureCounter();
                assertEquals(2L, counter.increment(jedis, "1", "counter-test", session, Duration.ofMinutes(1)));
                assertTrue(jedis.ttl(key) > 0L);
            } finally {
                jedis.del(key);
            }
        }
    }
}
