package com.ai.service;

import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.memory.EmbeddingClient;
import com.ai.memory.EsLtmStore;
import com.ai.repository.LongTermMemoryRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 长期记忆写路径（M2）：PII 硬过滤 → MySQL 事实源 → embedding → ES 派生索引 → 状态推进。
 *
 * <p><b>事实源优先</b>：MySQL 写入是权威动作，先落库（PENDING）再做向量化；
 * embed/ES 失败绝不回滚 MySQL——记忆不丢，留 PENDING 由补偿任务重试。
 * 这与"ES 挂了记忆也还在"的商用要求一致。
 *
 * <p><b>PII 双保险</b>：代码侧正则硬过滤是第一道防线（命中即拒写并告警），
 * prompt 约束是第二道（M3 蒸馏）。正则只做"明显 PII"兜底：手机号/身份证/订单号/银行卡，
 * 不追求覆盖全部自然语言 PII——那是 prompt 与合规审核的职责。
 *
 * <p><b>多实例</b>：无状态；DB/ES 均共享；写同一条记忆的幂等靠 MySQL 主键 + ES `_id=memory_id`。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LongTermMemoryService {

    private final LongTermMemoryRepository memoryRepository;
    private final EmbeddingClient embeddingClient;
    private final EsLtmStore esLtmStore;
    private final AiCsProperties properties;
    private final MeterRegistry meterRegistry;

    /** 明显 PII 正则：手机号 / 身份证 / 订单号 / 单笔金额（带货币符号）。 */
    private static final Pattern[] PII_PATTERNS = {
            Pattern.compile("1[3-9]\\d{9}"),                              // 中国大陆手机号
            Pattern.compile("\\d{17}[\\dXx]"),                            // 身份证号
            Pattern.compile("(ORD|ORDER)-?\\d{6,}"),                      // 订单号
            Pattern.compile("[¥￥$]\\s?\\d{3,}(?:\\.\\d{1,2})?")          // 单笔金额
    };

    private Counter rejectedCounter;
    private Counter writtenCounter;

    /** 注册写路径可观测计数器（PII 拒写 / 写入成功），用于拦截量与写入量观测。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.rejectedCounter = meterRegistry.counter("aics.memory.write.rejected");
        this.writtenCounter = meterRegistry.counter("aics.memory.write.success");
    }

    /**
     * 写入一条长期记忆（供 memory_save 工具与 M3 蒸馏调用）。
     *
     * @return 写入结果：OK / REJECTED_PII / DEGRADED（已落 MySQL 但向量化待补偿）
     */
    public WriteResult save(long tenantId, String userId, String content, String source, Long sourceTurnId) {
        AiCsProperties.Memory cfg = properties.getMemory();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return WriteResult.REJECTED_DISABLED;
        }
        if (content == null || content.isBlank()) {
            return WriteResult.REJECTED_EMPTY;
        }
        if (containsPii(content)) {
            rejectedCounter.increment();
            log.warn("长期记忆拒写：命中 PII/订单号/金额模式：tenant={} user={}", tenantId, userId);
            return WriteResult.REJECTED_PII;
        }

        // 身份快照：本方法可能在 AgentScope 的 boundedElastic 线程或补偿线程执行，
        // ThreadLocal 的 TenantContext 不会自动传播；必须显式设置，否则 MyBatis-Plus
        // 租户拦截器拿不到 tenantId，UPDATE 会被加 NULL 条件而静默失败（fail-closed 陷阱）。
        TenantContext.set(tenantId, userId);
        try {
            return doSave(tenantId, userId, content, source, sourceTurnId, cfg);
        } finally {
            TenantContext.clear();
        }
    }

    /** 实际写路径（调用方已设置 TenantContext）。 */
    private WriteResult doSave(long tenantId, String userId, String content, String source,
                               Long sourceTurnId, AiCsProperties.Memory cfg) {
        // 1. MySQL 事实源落库（PENDING）
        LongTermMemory entity = new LongTermMemory();
        entity.setTenantId(tenantId);
        entity.setUserId(userId);
        entity.setContent(content.trim());
        entity.setSource(source);
        entity.setStatus("ACTIVE");
        entity.setEmbeddingStatus("PENDING");
        entity.setSourceTurnId(sourceTurnId);
        memoryRepository.save(entity); // MyBatis-Plus 回填自增 id 到 entity
        Long id = entity.getId();
        writtenCounter.increment();
        log.info("长期记忆入库：id={} tenant={} user={} status=PENDING", id, tenantId, userId);

        // 2. 向量化（失败留 PENDING，不回滚事实源）
        try {
            float[] vector = embeddingClient.embed(entity.getContent());
            esLtmStore.upsert(id, tenantId, userId, entity.getContent(), "ACTIVE", null,
                    cfg.getEmbeddingModel(), vector);
            entity.setEmbeddingStatus("DONE");
            entity.setEmbeddingModel(cfg.getEmbeddingModel());
            memoryRepository.updateById(entity);
            log.info("长期记忆向量化完成：id={} model={}", id, cfg.getEmbeddingModel());
            return WriteResult.OK;
        } catch (Exception e) {
            log.warn("长期记忆向量化失败，留 PENDING 待补偿：id={} reason={}", id, e.getMessage());
            return WriteResult.DEGRADED;
        }
    }

    /** 补偿单条：重做 embed + ES upsert，成功置 DONE，失败次数超限置 FAILED。 */
    public boolean compensate(LongTermMemory memory, int attempt) {
        AiCsProperties.Memory cfg = properties.getMemory();
        // 补偿在调度线程执行（无请求身份）；显式设置身份供租户拦截器使用，finally 清理防泄漏
        TenantContext.set(memory.getTenantId(), memory.getUserId());
        try {
            return doCompensate(memory, attempt, cfg);
        } finally {
            TenantContext.clear();
        }
    }

    /** 实际补偿（调用方已设置 TenantContext）。 */
    private boolean doCompensate(LongTermMemory memory, int attempt, AiCsProperties.Memory cfg) {
        try {
            float[] vector = embeddingClient.embed(memory.getContent());
            esLtmStore.upsert(memory.getId(), memory.getTenantId(), memory.getUserId(),
                    memory.getContent(), memory.getStatus(), memory.getExpiresAt(),
                    cfg.getEmbeddingModel(), vector);
            memory.setEmbeddingStatus("DONE");
            memory.setEmbeddingModel(cfg.getEmbeddingModel());
            memoryRepository.updateById(memory);
            return true;
        } catch (Exception e) {
            log.warn("补偿失败：id={} attempt={} reason={}", memory.getId(), attempt, e.getMessage());
            if (attempt >= cfg.getCompensationMaxRetries()) {
                memory.setEmbeddingStatus("FAILED");
                memoryRepository.updateById(memory);
                log.error("长期记忆补偿超限：id={}，保持 FAILED 待下个窗口重试", memory.getId());
            }
            return false;
        }
    }

    /** 查询该用户全部记忆（供查看界面，按状态/时间倒序）。租户条件由拦截器注入。 */
    public List<LongTermMemory> listForUser(String userId) {
        return memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                .eq(LongTermMemory::getUserId, userId)
                .orderByDesc(LongTermMemory::getCreatedAt));
    }

    /**
     * 按 ID 批量取（召回注入 / 工具检索用）。
     *
     * <p>调用方来自 AgentScope 执行线程（ThreadLocal 身份不传播），因此显式传身份并设置快照，
     * 保证 MyBatis-Plus 租户拦截器加上正确的 tenant_id 条件（防跨租户读取）。
     */
    public List<LongTermMemory> getByIds(List<Long> ids, long tenantId, String userId) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        TenantContext.set(tenantId, userId);
        try {
            return memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                    .in(LongTermMemory::getId, ids));
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 补偿任务专用：跨租户扫描待向量化条目。
     *
     * <p>放在 service 层是为了遵守架构门禁（只有 service 可依赖 repository）；
     * mapper 层已标注忽略租户拦截器，理由见 LongTermMemoryMapper。
     */
    public List<LongTermMemory> listPendingForCompensation(int limit) {
        return memoryRepository.listPendingForCompensation(limit);
    }

    /** PII 检测：任一正则命中即拒写。公开给单测直接验证。 */
    public boolean containsPii(String content) {
        if (content == null) {
            return false;
        }
        for (Pattern p : PII_PATTERNS) {
            if (p.matcher(content).find()) {
                return true;
            }
        }
        return false;
    }

    /** 写入结果枚举：不吞语义，调用方据此决定是否提示用户。 */
    public enum WriteResult {
        OK, DEGRADED, REJECTED_PII, REJECTED_EMPTY, REJECTED_DISABLED
    }
}
