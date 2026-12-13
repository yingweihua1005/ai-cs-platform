package com.ai.service;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.memory.EmbeddingClient;
import com.ai.memory.EsLtmStore;
import com.ai.repository.LongTermMemoryRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * ES 派生索引全量重建（V12，codex P1-6）：从 MySQL 事实源重推 embed + upsert。
 *
 * <p><b>什么时候用</b>：ES 索引脏了、embedding 模型升级后需要重算向量、或迁移到新索引时。
 * MySQL 始终是事实源，重建是纯派生操作——不改任何业务状态，只把向量重新写入 ES。
 *
 * <p><b>就地重建</b>：写入配置里的当前索引（_id=memory_id），重复执行幂等。
 * 索引别名切换/灰度/回滚属于运维编排，不在本服务范围——需要零停机切换时可先把
 * ai.cs.memory.es-index 指到新索引再重建，验证通过后由运维切别名。
 *
 * <p><b>失败隔离</b>：单条 embed/ES 失败只计数 + WARN，不中断整批，也不改 MySQL 状态
 * （这些行仍是 DONE，但派生索引可能缺——下轮补偿不会重推它们；故重建报告要给出 failed 数供人工介入）。
 *
 * <p><b>多实例</b>：Redis SET NX PX + Lua token 释放，多 Pod 只有一个执行重建；
 * 分页游标是方法内局部变量，不依赖进程内共享状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryReindexService {

    /** 释放锁脚本（token 一致才删）。 */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /** 重建锁：与补偿/ES 删除锁分开，避免互相阻塞。 */
    private static final String LOCK_KEY = RedisKeys.PREFIX + "memory:reindex:lock";

    /** 单页扫描条数（有界，防拉爆内存）。 */
    private static final int PAGE_SIZE = 200;

    private final LongTermMemoryRepository memoryRepository;
    private final EmbeddingClient embeddingClient;
    private final EsLtmStore esLtmStore;
    private final AiCsProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;

    private Counter reindexedCounter;
    private Counter failedCounter;

    /** 注册指标。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.reindexedCounter = meterRegistry.counter("aics.memory.reindex.success");
        this.failedCounter = meterRegistry.counter("aics.memory.reindex.failed");
    }

    /**
     * 执行全量重建：分页扫描 ACTIVE 记忆 → 逐条 embed + upsert 到当前索引。
     *
     * <p>拿不到锁直接返回 -1（另一实例正在重建），避免多实例重复跑浪费 embed 配额。
     *
     * @return 成功重建条数；-1 表示已有实例在跑
     */
    public int reindexAll() {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                LOCK_KEY, token, Duration.ofMinutes(30));
        if (!Boolean.TRUE.equals(acquired)) {
            log.warn("ES 全量重建已有实例在执行，本次跳过");
            return -1;
        }
        int total = 0;
        int failed = 0;
        try {
            AiCsProperties.Memory cfg = properties.getMemory();
            int offset = 0;
            while (true) {
                List<LongTermMemory> page = memoryRepository.listActivePage(PAGE_SIZE, offset);
                if (page.isEmpty()) {
                    break;
                }
                for (LongTermMemory m : page) {
                    try {
                        float[] vector = embeddingClient.embed(m.getContent());
                        esLtmStore.upsert(m.getId(), m.getTenantId(), m.getUserId(), m.getContent(),
                                LongTermMemory.STATUS_ACTIVE, m.getExpiresAt(),
                                cfg.getEmbeddingModel(), vector);
                        total++;
                    } catch (Exception e) {
                        failed++;
                        log.warn("ES 重建单条失败（不中断）：id={} reason={}", m.getId(), e.getMessage());
                    }
                }
                offset += page.size();
                if (page.size() < PAGE_SIZE) {
                    break;
                }
            }
            reindexedCounter.increment(total);
            failedCounter.increment(failed);
            log.info("ES 全量重建完成：success={} failed={} index={}", total, failed, cfg.getEsIndex());
            return total;
        } finally {
            try {
                redisTemplate.execute(RELEASE_SCRIPT, List.of(LOCK_KEY), token);
            } catch (Exception ignore) {
                log.debug("重建锁释放失败，等待 TTL 自愈");
            }
        }
    }
}
