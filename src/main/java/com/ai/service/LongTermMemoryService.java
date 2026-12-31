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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * 长期记忆写路径（M2 + V12 修正）：PII 硬过滤 → 去重/墓碑比对 → MySQL 事实源 → embedding → ES → CAS 推进状态。
 *
 * <p><b>事实源优先 + 不回滚</b>：MySQL 写入是权威动作，先落库（PENDING）再做向量化；
 * embed/ES 失败绝不回滚 MySQL——记忆不丢，留 PENDING 由补偿任务重试。
 *
 * <p><b>V12 CAS 守卫（codex P0-1）</b>：向量化完成/补偿推进不再用旧实体 updateById，
 * 而是带 {@code id + status=ACTIVE + deleted_at IS NULL + version} 的条件更新。
 * 用户在 embed 窗口内删除时 version 已变、status 已为 DELETED，CAS 返回 0，
 * 旧实体绝无可能把状态覆盖回 ACTIVE。失败路径同样走 CAS，只写 attempt/退避，不回写整条实体。
 *
 * <p><b>去重与来源语义（V12）</b>：content_hash 唯一键挡住重复蒸馏/重复工具写入；
 * MANUAL 写 sourceSessionId、DISTILL 写 sourceTurnId + sourceSessionId；
 * assertionType/scope 随写入落库，供后续解释"这条事实从哪来、在什么范围成立"。
 *
 * <p><b>PII 双保险</b>：正则硬过滤是第一道防线；prompt 约束是第二道（M3 蒸馏）。
 *
 * <p><b>多实例</b>：无状态；DB/ES 共享；唯一键 + CAS 保证并发不重复、不复活。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LongTermMemoryService {
    private static final String EMBEDDED = "DONE";

    private final LongTermMemoryRepository memoryRepository;
    private final EmbeddingClient embeddingClient;
    private final EsLtmStore esLtmStore;
    private final AiCsProperties properties;
    private final MeterRegistry meterRegistry;
    /** 删除墓碑仓库（2026-12-12）：写路径前置比对，防已删内容被复活。 */
    private final MemoryDeleteTombstoneRepository tombstoneRepository;

    private Counter rejectedCounter;
    private Counter writtenCounter;
    private Counter compensationFailedCounter;
    private Counter tombstoneRejectedCounter;
    private Counter casConflictCounter;
    private Counter supersededCounter;

    /** 注册写路径计数器（拒写/成功/触顶/墓碑/CAS 冲突/更正停用）。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.rejectedCounter = meterRegistry.counter("aics.memory.write.rejected");
        this.writtenCounter = meterRegistry.counter("aics.memory.write.success");
        this.compensationFailedCounter = meterRegistry.counter("aics.memory.compensation.failed");
        this.tombstoneRejectedCounter = meterRegistry.counter("aics.memory.write.tombstone_rejected");
        this.casConflictCounter = meterRegistry.counter("aics.memory.write.cas_conflict");
        this.supersededCounter = meterRegistry.counter("aics.memory.superseded");
    }

    /**
     * 写入一条长期记忆（兼容旧签名：不传来源会话/断言类型/范围）。
     *
     * @return OK / REJECTED_PII / REJECTED_DELETED / REJECTED_DUPLICATE / DEGRADED
     */
    public WriteResult save(long tenantId, String userId, String content, String source, Long sourceTurnId) {
        return save(tenantId, userId, content, source, sourceTurnId, null, null, null, null, null);
    }

    /**
     * 写入一条长期记忆（兼容旧签名：不带更正关系）。
     *
     * @see #save(long, String, String, String, Long, Long, String, String, LocalDateTime, Long)
     */
    public WriteResult save(long tenantId, String userId, String content, String source, Long sourceTurnId,
                            Long sourceSessionId, String assertionType, String scope,
                            LocalDateTime expiresAt) {
        return save(tenantId, userId, content, source, sourceTurnId,
                sourceSessionId, assertionType, scope, expiresAt, null);
    }

    /**
     * 写入一条长期记忆（完整来源语义 + 更正关系）。
     *
     * @param sourceTurnId    轮次 ID（DISTILL 写；MANUAL 为 null）
     * @param sourceSessionId 会话 ID（MANUAL/DISTILL 都写，修正 V10 前把 sessionId 塞 turnId 的错误）
     * @param assertionType   USER_CONFIRMED / MODEL_INFERRED / SESSION_BOUND（null 归一 MODEL_INFERRED）
     * @param scope           GLOBAL / SESSION（null 归一 GLOBAL）
     * @param expiresAt       过期时间（SESSION_BOUND/scope=SESSION 时 null 则按配置自动赋 TTL）
     * @param supersedesId    被本条更正/替代的旧记忆 ID（蒸馏识别冲突后填；null 表示无更正关系）
     */
    public WriteResult save(long tenantId, String userId, String content, String source, Long sourceTurnId,
                            Long sourceSessionId, String assertionType, String scope,
                            LocalDateTime expiresAt, Long supersedesId) {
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

        // ThreadLocal 不跨 AgentScope 线程传播，显式快照供 MyBatis-Plus 租户拦截器使用。
        TenantContext.set(tenantId, userId);
        try {
            String contentHash = MemoryContentHash.hash(tenantId, userId, content);
            // 墓碑前置比对：用户曾删过该内容 → 拒绝重写（两条写路径共用本出口）。
            if (tombstoneRepository.existsByHash(contentHash)) {
                tombstoneRejectedCounter.increment();
                log.info("长期记忆墓碑拒写：tenant={} user={} hash={}",
                        tenantId, userId, contentHash.substring(0, 12));
                return WriteResult.REJECTED_DELETED;
            }
            // 有效期（V12，design §3.2）：显式 expiresAt 优先；会话级记忆未给值时按配置 TTL 自动归档。
            LocalDateTime effectiveExpiresAt = resolveExpiresAt(expiresAt, assertionType, scope, cfg);
            return doSave(tenantId, userId, content, source, sourceTurnId, sourceSessionId,
                    assertionType, scope, effectiveExpiresAt, supersedesId, contentHash, cfg);
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 解析记忆有效期（V12 有效期链路，对齐 design-context-memory.md §3.2「expires_at（TTL 归档）」）。
     *
     * <p>优先级：调用方显式给值 &gt; 会话级记忆（SESSION_BOUND / scope=SESSION）按配置 TTL &gt; 永久（null）。
     * 稳定偏好（GLOBAL/MODEL_INFERRED）不设 TTL——与"稳定事实可跨会话复用"的设计定位一致。
     *
     * @param explicit      调用方显式过期时间（非 null 时原样采用）
     * @param assertionType 断言类型
     * @param scope         作用范围
     * @param cfg           记忆配置（TTL 毫秒）
     * @return 实际写入事实源与 ES 的过期时间；null 表示永久有效
     */
    public static LocalDateTime resolveExpiresAt(LocalDateTime explicit, String assertionType,
                                           String scope, AiCsProperties.Memory cfg) {
        if (explicit != null) {
            return explicit;
        }
        boolean sessionBound = "SESSION_BOUND".equals(assertionType) || "SESSION".equals(scope);
        if (!sessionBound) {
            return null;
        }
        long ttlMs = cfg.getSessionMemoryTtlMs() == null ? 86_400_000L : cfg.getSessionMemoryTtlMs();
        // 上限 30 天，防止配置误填超大值导致 plusNanos 溢出；下限 1000ms 保证语义有效。
        long bounded = Math.max(1_000L, Math.min(ttlMs, 2_592_000_000L));
        return LocalDateTime.now().plusNanos(bounded * 1_000_000L);
    }

    /** 实际写路径（调用方已设置 TenantContext）：先落事实源，再异步向量化。 */
    private WriteResult doSave(long tenantId, String userId, String content, String source,
                               Long sourceTurnId, Long sourceSessionId, String assertionType,
                               String scope, LocalDateTime expiresAt, Long supersedesId,
                               String contentHash, AiCsProperties.Memory cfg) {
        LongTermMemory entity = new LongTermMemory();
        entity.setTenantId(tenantId);
        entity.setUserId(userId);
        entity.setContent(content.trim());
        entity.setContentHash(contentHash);
        entity.setSource(source);
        entity.setSourceTurnId(sourceTurnId);
        entity.setSourceSessionId(sourceSessionId);
        entity.setAssertionType(assertionType == null ? "MODEL_INFERRED" : assertionType);
        entity.setScope(scope == null ? "GLOBAL" : scope);
        entity.setExpiresAt(expiresAt);
        // 更正语义（V12）：指向被本条覆盖的旧记忆 ID；旧条由 supersede() CAS 停用，物理保留。
        entity.setSupersedesId(supersedesId);
        entity.setStatus("ACTIVE");
        entity.setEmbeddingStatus("PENDING");
        entity.setEmbeddingAttempts(0);
        entity.setVersion(0);
        var parent = com.ai.diagnostic.TurnTrace.current();
        var insert = parent.child("MEMORY_DB", "保存记忆条目").attr("sourceSession", sourceSessionId);
        try {
            // 唯一键 uk_ltm_content 兜住并发下同一内容重复写入（多实例）。
            if (!memoryRepository.save(entity)) {
                throw new IllegalStateException("记忆条目未写入");
            }
            insert.attr("memoryId", entity.getId()).finish("OK", "记忆已入库，等待索引");
        } catch (DuplicateKeyException e) {
            insert.finish("OK", "相同内容已存在，未重复写入");
            log.info("长期记忆去重：同内容已存在 tenant={} user={} hash={}",
                    tenantId, userId, contentHash.substring(0, 12));
            return WriteResult.REJECTED_DUPLICATE;
        }
        Long id = entity.getId();
        writtenCounter.increment();
        log.info("长期记忆入库：id={} tenant={} user={} status=PENDING source={}", id, tenantId, userId, source);

        var stage = parent.child("EMBED", "记忆文本向量化").attr("memoryId", id).attr("model", cfg.getEmbeddingModel());
        try {
            float[] vector = embeddingClient.embed(entity.getContent());
            stage.attr("dimensions", vector.length).finish("OK", "已生成记忆向量");
            stage = parent.child("MEMORY_INDEX", "写入向量索引").attr("memoryId", id);
            esLtmStore.upsert(id, tenantId, userId, entity.getContent(), "ACTIVE", expiresAt,
                    cfg.getEmbeddingModel(), vector);
            stage.finish("OK", "索引已写入");
            stage = parent.child("MEMORY_CONFIRM", "确认向量状态").attr("memoryId", id);
            // CAS 推进：带 version + ACTIVE + deleted_at IS NULL 守卫（V12 核心修复）。
            if (!memoryRepository.casUpdateEmbedding(id, 0, EMBEDDED, cfg.getEmbeddingModel(), 0, null)) {
                stage.finish("FAILED", "记忆已删除或版本冲突，清理派生文档");
                casConflictCounter.increment();
                // 被并发删除：清理可能刚写入的 ES 派生文档，绝不让旧实体复活。
                try {
                    esLtmStore.delete(id);
                } catch (Exception ignore) {
                    log.debug("CAS 冲突后清理 ES 文档失败，交给删除 outbox：id={}", id);
                }
                log.warn("向量化完成时记忆已被删除/版本变化，CAS 拒绝回写：id={}", id);
                return WriteResult.OK;
            }
            stage.finish("OK", "向量状态已确认");
            log.info("长期记忆向量化完成：id={} model={}", id, cfg.getEmbeddingModel());
            return WriteResult.OK;
        } catch (Exception e) {
            stage.finish("FAILED", EmbeddingClient.failureNote(e) + "，等待补偿");
            log.warn("长期记忆向量化失败，留 PENDING 待补偿：id={} reason={}", id, e.getClass().getSimpleName());
            return WriteResult.DEGRADED;
        }
    }

    /**
     * 补偿单条：重做 embed + ES upsert，CAS 推进状态。
     *
     * <p>attempt 由调用方从持久化计数 +1 得到（首次为 1），跨窗口/跨实例真实累计。
     * 失败时按 attempt 指数退避写 next_retry_at，触顶置 FAILED 并告警一次。
     *
     * @return true 表示本轮补偿结束（成功或被并发删除）；false 表示失败待下轮
     */
    public boolean compensate(LongTermMemory memory, int attempt) {
        TenantContext.set(memory.getTenantId(), memory.getUserId());
        try {
            return doCompensate(memory, attempt, properties.getMemory());
        } finally {
            TenantContext.clear();
        }
    }

    /** 实际补偿（调用方已设 TenantContext）：成功清零计数；失败写 attempt + 退避，全部 CAS。 */
    private boolean doCompensate(LongTermMemory memory, int attempt, AiCsProperties.Memory cfg) {
        try {
            float[] vector = embeddingClient.embed(memory.getContent());
            esLtmStore.upsert(memory.getId(), memory.getTenantId(), memory.getUserId(),
                    memory.getContent(), memory.getStatus(), memory.getExpiresAt(),
                    cfg.getEmbeddingModel(), vector);
            if (!memoryRepository.casUpdateEmbedding(memory.getId(), versionOf(memory), EMBEDDED,
                    cfg.getEmbeddingModel(), 0, null)) {
                casConflictCounter.increment();
                log.warn("补偿完成时记忆已被删除/版本变化，CAS 拒绝回写：id={}", memory.getId());
                try {
                    esLtmStore.delete(memory.getId());
                } catch (Exception ignore) {
                    log.debug("CAS 冲突后清理 ES 文档失败，交给删除 outbox：id={}", memory.getId());
                }
                return true;
            }
            return true;
        } catch (Exception e) {
            int attempts = attempt;
            boolean terminal = attempts >= cfg.getCompensationMaxRetries();
            LocalDateTime nextRetry = terminal ? null
                    : LocalDateTime.now().plusNanos(backoffMs(attempts, cfg) * 1_000_000L);
            boolean advanced = memoryRepository.casUpdateEmbedding(memory.getId(), versionOf(memory),
                    terminal ? "FAILED" : "PENDING", memory.getEmbeddingModel(), attempts, nextRetry);
            if (!advanced) {
                casConflictCounter.increment();
                log.warn("补偿失败但 CAS 未推进（已删除或并发变更）：id={} attempt={}", memory.getId(), attempts);
                return true;
            }
            if (terminal) {
                if (attempts == cfg.getCompensationMaxRetries()) {
                    compensationFailedCounter.increment();
                    log.error("长期记忆补偿触顶：id={} attempt={}，置 FAILED 等人工重放", memory.getId(), attempts);
                }
            }
            log.warn("补偿失败：id={} attempt={} nextRetry={} reason={}",
                    memory.getId(), attempts, nextRetry, e.getMessage());
            return false;
        }
    }

    /** 指数退避：baseMs * 2^(attempt-1)，封顶 5 分钟，防持续失败条目占满批次。 */
    static long backoffMs(int attempt, AiCsProperties.Memory cfg) {
        long base = 1000L;
        int exp = Math.max(0, Math.min(attempt - 1, 8));
        long value = base << exp;
        return Math.min(value, 300_000L);
    }

    /** 版本号读取：历史行 version 为 NULL 时按 0 处理（V12 迁移默认 0，防御性兜底）。 */
    private static int versionOf(LongTermMemory memory) {
        return memory.getVersion() == null ? 0 : memory.getVersion();
    }

    /** 查询该用户全部记忆（供查看界面，按状态/时间倒序）。 */
    public List<LongTermMemory> listForUser(String userId) {
        return memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                .eq(LongTermMemory::getUserId, userId)
                .orderByDesc(LongTermMemory::getCreatedAt));
    }

    /**
     * 按 ID 批量取（召回注入 / 工具检索用）：只认 ACTIVE、未过期、属于当前 user 的行。
     *
     * <p>回表复核是删除一致性的最后一道闸：ES 物理删有延迟窗口，窗口内旧文档仍可能命中；
     * 这里只认 MySQL 事实源，已删/停用/过期/他人条目一律不进注入段。
     * 返回顺序按传入 ids（ES 相似度排名）保持，避免回表 ORDER BY 破坏相关度。
     */
    public List<LongTermMemory> getByIds(List<Long> ids, long tenantId, String userId) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        TenantContext.set(tenantId, userId);
        try {
            LocalDateTime now = LocalDateTime.now();
            List<LongTermMemory> rows = memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                    .in(LongTermMemory::getId, ids)
                    .eq(LongTermMemory::getStatus, LongTermMemory.STATUS_ACTIVE)
                    .eq(LongTermMemory::getUserId, userId)
                    .and(w -> w.isNull(LongTermMemory::getExpiresAt)
                            .or().gt(LongTermMemory::getExpiresAt, now)));
            java.util.Map<Long, LongTermMemory> byId = new java.util.HashMap<>();
            for (LongTermMemory m : rows) {
                byId.put(m.getId(), m);
            }
            List<LongTermMemory> ordered = new java.util.ArrayList<>(ids.size());
            for (Long id : ids) {
                LongTermMemory m = byId.get(id);
                if (m != null) {
                    ordered.add(m);
                }
            }
            return ordered;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 蒸馏 prompt 上下文：取该用户最近的 ACTIVE 未过期记忆（id + content），供小模型识别同义覆盖。
     *
     * <p>对齐 design-context-memory.md §3.2「蒸馏时 conflict 提示」——模型看到已有记忆才能判断
     * 新事实是否覆盖旧条目。只取 ACTIVE 且未过期，避免把已停用/已删内容塞进 prompt 造成误更正。
     * 条数由调用方上限约束（有界，防 prompt 撑爆）。内部显式设身份，符合 service 层租户约定。
     *
     * @param limit 最多返回条数（有界）
     * @return 可作为更正候选的记忆（按 id 降序，最近优先）
     */
    public List<LongTermMemory> listActiveForCorrection(long tenantId, String userId, int limit) {
        TenantContext.set(tenantId, userId);
        try {
            LocalDateTime now = LocalDateTime.now();
            List<LongTermMemory> rows = memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                    .eq(LongTermMemory::getUserId, userId)
                    .eq(LongTermMemory::getStatus, LongTermMemory.STATUS_ACTIVE)
                    .and(w -> w.isNull(LongTermMemory::getExpiresAt)
                            .or().gt(LongTermMemory::getExpiresAt, now))
                    .orderByDesc(LongTermMemory::getId));
            if (rows.size() <= limit) {
                return rows;
            }
            return new java.util.ArrayList<>(rows.subList(0, limit));
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 更正语义（V12）：把被新记忆覆盖的旧记忆置 INACTIVE + 清理 ES 派生文档（design §3.2）。
     *
     * <p><b>语义</b>：蒸馏 prompt 识别「同义新记忆覆盖旧记忆」后，调用方先写入新条（带 supersedesId），
     * 再调本方法停用旧条。旧条物理保留（add-only 审计惯例），仅 status=INACTIVE 让回表过滤挡住它；
     * 不写墓碑、不写删除审计——墓碑是"用户主动删除"语义，与"语义更正"不同，不可混用。
     *
     * <p><b>归属校验 fail-closed</b>：旧 id 必须属于当前 tenant/user 且为 ACTIVE；跨租户、已删、已停用
     * 一律当无效引用忽略（防模型幻觉 id 越权停用他人记忆），返回 false 不影响新条写入。
     *
     * <p><b>并发与降级</b>：CAS 带 version 守卫，并发更正只有一个生效。ES 派生文档删除失败仅 WARN——
     * 回表复核（status=ACTIVE）+ 全量重建双兜底，ES 残留不会导致旧记忆被注入。
     *
     * @param oldId    被替代的旧记忆 ID（来自蒸馏产出，需校验归属）
     * @param tenantId 当前租户（调用方身份，非模型传参）
     * @param userId   当前用户（调用方身份，非模型传参）
     * @return true 表示本次确实停用了一条旧记忆；false 表示引用无效或并发冲突
     */
    public boolean supersede(long oldId, long tenantId, String userId) {
        TenantContext.set(tenantId, userId);
        try {
            LongTermMemory old = memoryRepository.getById(oldId);
            if (old == null || !java.util.Objects.equals(tenantId, old.getTenantId())
                    || !java.util.Objects.equals(userId, old.getUserId())
                    || !LongTermMemory.STATUS_ACTIVE.equals(old.getStatus())) {
                log.warn("更正引用无效（跨租户/已删/不存在），忽略：oldId={} tenant={} user={}",
                        oldId, tenantId, userId);
                return false;
            }
            if (!memoryRepository.casDeactivate(oldId, versionOf(old))) {
                casConflictCounter.increment();
                log.warn("更正 CAS 未命中（并发变更），忽略：oldId={}", oldId);
                return false;
            }
            try {
                esLtmStore.delete(oldId);
            } catch (Exception e) {
                // ES 是派生索引：删除失败不影响正确性（回表挡住旧条 + 重建兜底），只记 WARN。
                log.warn("更正旧记忆 ES 文档清理失败（不影响事实源）：oldId={} reason={}",
                        oldId, e.getMessage());
            }
            supersededCounter.increment();
            log.info("记忆更正完成：oldId={} tenant={} user={}", oldId, tenantId, userId);
            return true;
        } finally {
            TenantContext.clear();
        }
    }

    /** 人工重放：把当前租户/用户的 FAILED 记忆清退避、置 PENDING。 */
    public int replayFailed(long tenantId, String userId) {
        TenantContext.set(tenantId, userId);
        try {
            int n = memoryRepository.resetFailedForReplay(userId);
            log.info("记忆补偿人工重放：tenant={} user={} reset={}", tenantId, userId, n);
            return n;
        } finally {
            TenantContext.clear();
        }
    }

    /** 补偿任务专用：跨租户扫描待向量化条目（mapper 层忽略租户拦截器）。 */
    public List<LongTermMemory> listPendingForCompensation(int limit) {
        return memoryRepository.listPendingForCompensation(limit);
    }

    /** PII 检测：任一「记忆拒写集」正则命中即拒写。 */
    public boolean containsPii(String content) {
        return PiiPatterns.containsMemoryReject(content);
    }

    /** 写入结果枚举：不吞语义，调用方据此决定是否提示用户。 */
    public enum WriteResult {
        /** 写入成功。 */
        OK,
        /** 已保存，向量化待补偿。 */
        DEGRADED,
        /** 拒绝个人信息。 */
        REJECTED_PII,
        /** 忽略空内容。 */
        REJECTED_EMPTY,
        /** 记忆已停用。 */
        REJECTED_DISABLED,
        /** 被删除记录禁止复活。 */
        REJECTED_DELETED,
        /** 拒写：内容哈希命中唯一键，同内容已存在（V12 去重，防重复蒸馏） */
        REJECTED_DUPLICATE
    }
}
