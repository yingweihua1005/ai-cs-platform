package com.ai.service;

import com.ai.common.PiiPatterns;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.memory.EmbeddingClient;
import com.ai.memory.EsLtmStore;
import com.ai.memory.MemoryContentHash;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.MemoryDeleteTombstoneRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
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
    /** 删除墓碑仓库（2026-12-12 合规删除）：写路径前置比对，防已删内容被复活。 */
    private final MemoryDeleteTombstoneRepository tombstoneRepository;

    /**
     * 记忆拒写集已提取到 {@link PiiPatterns}（tasks §5 D-G-5：输出打码集与记忆拒写集分离，
     * 单一事实源）。本类只保留"任一命中即拒写"的政策语义，正则维护收口到公共类。
     */
    private Counter rejectedCounter;
    private Counter writtenCounter;
    private Counter compensationFailedCounter;
    /** 墓碑拒写计数（2026-12-12）：已删内容被召回/蒸馏重写时 +1，观测"复活尝试"频率。 */
    private Counter tombstoneRejectedCounter;

    /** 注册写路径可观测计数器（PII 拒写 / 写入成功 / 补偿触顶告警 / 墓碑拒写），用于拦截量与失败观测。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.rejectedCounter = meterRegistry.counter("aics.memory.write.rejected");
        this.writtenCounter = meterRegistry.counter("aics.memory.write.success");
        this.compensationFailedCounter = meterRegistry.counter("aics.memory.compensation.failed");
        this.tombstoneRejectedCounter = meterRegistry.counter("aics.memory.write.tombstone_rejected");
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
        // 租户拦截器拿不到 tenantId，UPDATE 与墓碑查询会被加 NULL 条件而静默失效（fail-closed 陷阱）。
        TenantContext.set(tenantId, userId);
        try {
            // 墓碑前置比对（2026-12-12 合规删除）：内容哈希命中说明用户曾删过这条，
            // 拒绝重写——否则 M3 蒸馏下次会把同一偏好原样写回，删除形同虚设。
            // 放在 PII 过滤之后、落库之前：两条写路径（工具/蒸馏）共用本出口，统一拦截。
            String contentHash = MemoryContentHash.hash(tenantId, userId, content);
            if (tombstoneRepository.existsByHash(contentHash)) {
                tombstoneRejectedCounter.increment();
                log.info("长期记忆墓碑拒写（用户已删除过该内容）：tenant={} user={} hash={}",
                        tenantId, userId, contentHash.substring(0, 12));
                return WriteResult.REJECTED_DELETED;
            }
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
        // MyBatis-Plus 回填自增 id 到 entity
        memoryRepository.save(entity);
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

    /**
     * 补偿单条：重做 embed + ES upsert，成功置 DONE 并清零计数，失败累加计数、超限才置 FAILED。
     *
     * <p><b>attempt 语义（缺陷修复的关键）</b>：由调用方从实体持久化的 {@code embedding_attempts}
     * 计算得到（首次为 1）。计数落在 MySQL 事实源，多实例下任一 Pod 扫描都能读到真实累计值，
     * 不再固定传 1 导致「FAILED 与告警永不可达」的无限重试。
     *
     * @param memory  待补偿条目（其 embeddingAttempts 为上次失败累计值）
     * @param attempt 本次是第几次尝试（= 已累计失败数 + 1，首次为 1）
     * @return true 表示补偿成功（已置 DONE），false 表示本次失败
     */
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

    /** 实际补偿（调用方已设置 TenantContext）。成功清零计数；失败累加、触顶置 FAILED 并告警一次。 */
    private boolean doCompensate(LongTermMemory memory, int attempt, AiCsProperties.Memory cfg) {
        try {
            float[] vector = embeddingClient.embed(memory.getContent());
            esLtmStore.upsert(memory.getId(), memory.getTenantId(), memory.getUserId(),
                    memory.getContent(), memory.getStatus(), memory.getExpiresAt(),
                    cfg.getEmbeddingModel(), vector);
            memory.setEmbeddingStatus("DONE");
            memory.setEmbeddingModel(cfg.getEmbeddingModel());
            // 成功即清零连续失败计数，下次再失败从 1 重新累计（避免历史失败污染后续判定）
            memory.setEmbeddingAttempts(0);
            memoryRepository.updateById(memory);
            return true;
        } catch (Exception e) {
            // 失败计数必须持久化：否则多实例每轮都从头数，永远触不到上限
            memory.setEmbeddingAttempts(attempt);
            if (attempt >= cfg.getCompensationMaxRetries()) {
                memory.setEmbeddingStatus("FAILED");
                // 仅在首次触顶时告警一次；attempt>max 的下个窗口仍会重试，但不重复刷告警
                if (attempt == cfg.getCompensationMaxRetries()) {
                    compensationFailedCounter.increment();
                    log.error("长期记忆补偿连续失败达上限：id={}，attempt={}，置 FAILED 待下个窗口重试",
                            memory.getId(), attempt);
                }
            }
            // 无论是否触顶都要回写计数（触顶额外写 FAILED 状态），保证累计值跨窗口、跨实例有效
            memoryRepository.updateById(memory);
            log.warn("补偿失败：id={} attempt={} reason={}", memory.getId(), attempt, e.getMessage());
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
            // 回表复核（2026-12-12 合规删除）：ES 物理删有延迟窗口，窗口内旧文档仍可能命中。
            // 这里只认 MySQL 事实源里 ACTIVE + 未过期 + 属于当前 user 的行——已删/停用/过期/他人
            // 条目一律不进注入段，避免"删了又被召回"和跨用户串记忆。
            LocalDateTime now = LocalDateTime.now();
            return memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                    .in(LongTermMemory::getId, ids)
                    .eq(LongTermMemory::getStatus, LongTermMemory.STATUS_ACTIVE)
                    .eq(LongTermMemory::getUserId, userId)
                    .and(w -> w.isNull(LongTermMemory::getExpiresAt)
                            .or().gt(LongTermMemory::getExpiresAt, now)));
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

    /** PII 检测：任一「记忆拒写集」正则命中即拒写。公开给单测直接验证；正则事实源在 PiiPatterns。 */
    public boolean containsPii(String content) {
        return PiiPatterns.containsMemoryReject(content);
    }

    /** 写入结果枚举：不吞语义，调用方据此决定是否提示用户。 */
    public enum WriteResult {
        /** 全链路成功（MySQL + ES 都落）。 */
        OK,
        /** 主事实源成功但向量索引降级（补偿任务会补）。 */
        DEGRADED,
        /** 拒写：命中 PII。 */
        REJECTED_PII,
        /** 拒写：蒸馏产物为空。 */
        REJECTED_EMPTY,
        /** 拒写：租户/用户记忆功能停用。 */
        REJECTED_DISABLED,
        /** 拒写（2026-12-12）：命中删除墓碑，用户曾删除过该内容，防复活。 */
        REJECTED_DELETED
    }
}
