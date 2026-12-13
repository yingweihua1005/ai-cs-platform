package com.ai.service;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.entity.LongTermMemory;
import com.ai.entity.MemoryDeleteAudit;
import com.ai.entity.MemoryDeleteTombstone;
import com.ai.entity.MemoryEsDeleteOutbox;
import com.ai.memory.MemoryContentHash;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.MemoryDeleteAuditRepository;
import com.ai.repository.MemoryDeleteTombstoneRepository;
import com.ai.repository.MemoryEsDeleteOutboxRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 长期记忆合规删除服务（V10 + V12 修正）。
 *
 * <p><b>事务边界（codex P0-1 修复）</b>：软删 CAS、墓碑、审计、ES 删除 outbox 四条写入
 * 全部在同一个数据库事务内——中断时整体回滚，不会出现「已删但没墓碑/没审计」的半状态。
 * ES 物理删除是外部派生索引操作，不能进 DB 事务，改为 outbox 由独立 job 重试（见 MemoryEsDeleteJob）。
 *
 * <p><b>CAS 幂等</b>：软删带 status≠DELETED + version 守卫，并发下只有一个实例 affected=1；
 * 另一个返回 0，不重复写墓碑/审计。v10 的「先 getById 看状态」检查仍有，但不能替代 CAS。
 *
 * <p><b>身份 fail-closed</b>：identity 必须来自 TenantContext；跨租户 id 一律 404。
 *
 * <p><b>多实例</b>：状态全在共享 MySQL，事务由数据库行锁保证；本类无状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryDeleteService {

    /** 单条删除范围（审计 scope）。 */
    private static final String SCOPE_SINGLE = "SINGLE";

    /** 全清范围（审计 scope）。 */
    private static final String SCOPE_ALL = "ALL";

    private final LongTermMemoryRepository memoryRepository;
    private final MemoryDeleteTombstoneRepository tombstoneRepository;
    private final MemoryDeleteAuditRepository auditRepository;
    private final MemoryEsDeleteOutboxRepository esDeleteOutboxRepository;
    private final MeterRegistry meterRegistry;

    private Counter deletedCounter;

    /** 注册删除计数器（实际删除条数）。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.deletedCounter = meterRegistry.counter("aics.memory.delete.success");
    }

    /**
     * 单条删除：事务内 CAS 软删 + 墓碑 + 审计 + ES 删除任务入队。
     *
     * <p>已是 DELETED 视为幂等成功返回 0；CAS 冲突（并发另一实例先删）同样返回 0。
     *
     * @return 本次实际置 DELETED 的条数（0 或 1）
     */
    @Transactional(rollbackFor = Exception.class)
    public int deleteOne(long memoryId) {
        TenantContext.Identity identity = requireIdentity();
        TenantContext.set(identity.getTenantId(), identity.getUserId());
        try {
            LongTermMemory m = memoryRepository.getById(memoryId);
            if (m == null || !Objects.equals(identity.getUserId(), m.getUserId())
                    || !Objects.equals(identity.getTenantId(), m.getTenantId())) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            if (LongTermMemory.STATUS_DELETED.equals(m.getStatus())) {
                log.info("记忆已删除，幂等跳过：id={}", memoryId);
                return 0;
            }
            int deleted = softDeleteAndRecord(List.of(m), identity, SCOPE_SINGLE, memoryId);
            log.info("单条记忆删除完成：id={} tenant={} user={} deleted={}",
                    memoryId, identity.getTenantId(), identity.getUserId(), deleted);
            return deleted;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 全量清空当前用户长期记忆（不动 session_summary——按用户拍板范围）。
     *
     * @return 本次实际置 DELETED 的条数
     */
    @Transactional(rollbackFor = Exception.class)
    public int deleteAll() {
        TenantContext.Identity identity = requireIdentity();
        TenantContext.set(identity.getTenantId(), identity.getUserId());
        try {
            List<LongTermMemory> active = memoryRepository.list(new LambdaQueryWrapper<LongTermMemory>()
                    .eq(LongTermMemory::getUserId, identity.getUserId())
                    .ne(LongTermMemory::getStatus, LongTermMemory.STATUS_DELETED));
            if (active.isEmpty()) {
                log.info("全清记忆：无可删除条目 tenant={} user={}",
                        identity.getTenantId(), identity.getUserId());
                return 0;
            }
            int count = softDeleteAndRecord(active, identity, SCOPE_ALL, null);
            log.info("记忆全清完成：tenant={} user={} deleted={}",
                    identity.getTenantId(), identity.getUserId(), count);
            return count;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 事务内执行删除四件事：CAS 软删 → 墓碑 → ES 删除任务入队 → 审计。
     *
     * <p>顺序理由：CAS 软删是权威动作且决定幂等；只有 affected=1 的行才写墓碑与入队；
     * 墓碑防内容复活，比 ES 派生索引清理更关键；审计最后写实际删除条数。
     * 任一步抛异常，事务整体回滚（MySQL 状态不变）。
     *
     * @param targets  已按身份过滤、排除 DELETED 的候选
     * @param identity 当前身份
     * @param scope    审计范围 SINGLE / ALL
     * @param memoryId 单条目标；全清为 null
     * @return 实际删除条数
     */
    private int softDeleteAndRecord(List<LongTermMemory> targets, TenantContext.Identity identity,
                                    String scope, Long memoryId) {
        LocalDateTime now = LocalDateTime.now();
        int deleted = 0;
        for (LongTermMemory m : targets) {
            // version 为 NULL 的历史行按 0 处理（V12 迁移已回填，防御性兜底）
            int version = m.getVersion() == null ? 0 : m.getVersion();
            if (!memoryRepository.casSoftDelete(m.getId(), version, now)) {
                // 并发删除或版本变化：不写墓碑/入队/计数，避免重复副作用
                log.info("删除 CAS 未命中（并发已删或版本变化）：id={}", m.getId());
                continue;
            }
            String hash = MemoryContentHash.hash(identity.getTenantId(), identity.getUserId(), m.getContent());
            saveTombstone(identity, hash, now);
            enqueueEsDelete(identity, m.getId(), now);
            deleted++;
        }
        if (deleted > 0) {
            deletedCounter.increment(deleted);
            // append-only 审计：只记范围与条数，不含正文；只在真删了条目时写一条
            saveAudit(identity, scope, memoryId, deleted, now);
        }
        return deleted;
    }

    /** 写墓碑：唯一键冲突（并发删除同一内容）视为已存在，幂等跳过。 */
    private void saveTombstone(TenantContext.Identity identity, String hash, LocalDateTime now) {
        if (tombstoneRepository.existsByHash(hash)) {
            return;
        }
        MemoryDeleteTombstone tombstone = new MemoryDeleteTombstone();
        tombstone.setTenantId(identity.getTenantId());
        tombstone.setUserId(identity.getUserId());
        tombstone.setContentHash(hash);
        tombstone.setCreatedAt(now);
        try {
            tombstoneRepository.save(tombstone);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            log.debug("墓碑并发写入命中唯一键，视为已存在：user={}", identity.getUserId());
        }
    }

    /** ES 删除任务入队：同一事务内落库，job 异步删派生索引并重试。 */
    private void enqueueEsDelete(TenantContext.Identity identity, long memoryId, LocalDateTime now) {
        try {
            MemoryEsDeleteOutbox task = new MemoryEsDeleteOutbox();
            task.setTenantId(identity.getTenantId());
            task.setUserId(identity.getUserId());
            task.setMemoryId(memoryId);
            task.setStatus(MemoryEsDeleteOutbox.STATUS_PENDING);
            task.setAttempts(0);
            task.setNextRetryAt(null);
            task.setCreatedAt(now);
            task.setUpdatedAt(now);
            esDeleteOutboxRepository.save(task);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            log.debug("ES 删除任务已入队（唯一键命中）：id={}", memoryId);
        }
    }

    /** 写一条删除审计（append-only）。 */
    private void saveAudit(TenantContext.Identity identity, String scope, Long memoryId,
                           int deletedCount, LocalDateTime now) {
        MemoryDeleteAudit audit = new MemoryDeleteAudit();
        audit.setTenantId(identity.getTenantId());
        audit.setUserId(identity.getUserId());
        audit.setOperatorId(identity.getUserId());
        audit.setScope(scope);
        audit.setMemoryId(memoryId);
        audit.setDeletedCount(deletedCount);
        audit.setCreatedAt(now);
        auditRepository.save(audit);
    }

    /** 读取当前身份；无身份即 401。 */
    private TenantContext.Identity requireIdentity() {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null || identity.getTenantId() == null
                || identity.getUserId() == null || identity.getUserId().isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return identity;
    }
}
