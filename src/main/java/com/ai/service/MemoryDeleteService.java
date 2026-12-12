package com.ai.service;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.entity.LongTermMemory;
import com.ai.entity.MemoryDeleteAudit;
import com.ai.entity.MemoryDeleteTombstone;
import com.ai.memory.EsLtmStore;
import com.ai.memory.MemoryContentHash;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.MemoryDeleteAuditRepository;
import com.ai.repository.MemoryDeleteTombstoneRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 长期记忆合规删除服务（2026-12-12，用户数据主权）。
 *
 * <p><b>事实源优先 + 不复活</b>：删得以 MySQL 置 {@code DELETED} 为权威动作；随后写 tombstone
 * （内容哈希，堵住蒸馏/工具复活）、删 ES 派生文档、写 append-only 审计。ES 删除失败不回滚
 * MySQL——召回侧 getByIds 已复核 status，延迟窗口内也不会把已删条目注入。
 *
 * <p><b>身份 fail-closed</b>：identity 必须来自 TenantContext（过滤器注入，不可伪造）；
 * 跨租户 id 一律当作不存在（404），不泄漏资源存在性。请求参数不接受 tenant/user。
 *
 * <p><b>幂等</b>：单条重复删除返回已删数量 0、不重复审计；全清以本轮非 DELETED 行为准；
 * tombstone 唯一键 {@code (tenant,user,hash)} 兜住并发。
 *
 * <p><b>多实例</b>：本类无状态，删除状态/tombstone/审计全在共享 MySQL，ES 删除幂等
 * （文档不存在视为成功），单例可安全并发。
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
    private final EsLtmStore esLtmStore;
    private final MeterRegistry meterRegistry;

    private Counter deletedCounter;
    private Counter esFailedCounter;

    /** 注册删除可观测计数器（成功删除条数 / ES 删除失败次数）。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.deletedCounter = meterRegistry.counter("aics.memory.delete.success");
        this.esFailedCounter = meterRegistry.counter("aics.memory.delete.es_failed");
    }

    /**
     * 单条删除：先置 MySQL DELETED（事实源），再 tombstone → ES → 审计。
     *
     * <p>归属校验：id 不存在或不属于当前用户返回 404（与跨租户同语义，不泄漏存在性）。
     * 已是 DELETED 视为幂等成功，返回 0 且不重复写墓碑/审计。
     *
     * @param memoryId 目标记忆 id
     * @return 本次实际置 DELETED 的条数（0 或 1）
     */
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
            int count = softDeleteAndRecord(List.of(m), identity, SCOPE_SINGLE, memoryId);
            log.info("单条记忆删除完成：id={} tenant={} user={}", memoryId,
                    identity.getTenantId(), identity.getUserId());
            return count;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 全量清空当前用户长期记忆（不动 session_summary——那是会话存档，按用户拍板范围）。
     *
     * @return 本次实际置 DELETED 的条数
     */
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
     * 执行软删主链路：MySQL 置 DELETED → 每条写 tombstone → 删 ES → 写一条审计。
     *
     * <p>顺序理由：MySQL 是事实源必须先落；tombstone 比 ES 更关键（防复活），故紧随其后；
     * ES 删除失败只记数不抛（事实源已删，召回侧复核拦截）；审计最后写，记录"本次实际删了几条"。
     *
     * @param targets   待删条目（调用方已按身份过滤且排除 DELETED）
     * @param identity  当前身份
     * @param scope     审计范围 SINGLE/ALL
     * @param memoryId  单条删除目标 id；全清传 null
     * @return 实际删除条数
     */
    private int softDeleteAndRecord(List<LongTermMemory> targets, TenantContext.Identity identity,
                                    String scope, Long memoryId) {
        LocalDateTime now = LocalDateTime.now();
        int deleted = 0;
        for (LongTermMemory m : targets) {
            // 1. MySQL 事实源置 DELETED（权威动作；按 id 更新，租户条件由拦截器兜底）
            m.setStatus(LongTermMemory.STATUS_DELETED);
            m.setDeletedAt(now);
            memoryRepository.updateById(m);

            // 2. tombstone：内容哈希落库，防蒸馏/工具把同一内容原样写回
            String hash = MemoryContentHash.hash(identity.getTenantId(), identity.getUserId(), m.getContent());
            saveTombstone(identity, hash, now);

            // 3. ES 派生索引删除：失败记 ERROR + counter，不回滚 MySQL 事实源
            try {
                esLtmStore.delete(m.getId());
            } catch (Exception e) {
                esFailedCounter.increment();
                log.error("记忆 ES 删除失败（MySQL 已置 DELETED，召回侧复核拦截）：id={} reason={}",
                        m.getId(), e.getMessage());
            }
            deleted++;
        }
        deletedCounter.increment(deleted);

        // 4. append-only 审计：只记范围与条数，不含正文
        saveAudit(identity, scope, memoryId, deleted, now);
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
            // 并发删除同一内容：唯一键兜底，墓碑已存在，语义成立
            log.debug("墓碑并发写入命中唯一键，视为已存在：user={}", identity.getUserId());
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

    /** 读取当前身份；无身份即 401（fail-closed，正常请求由过滤器已挡）。 */
    private TenantContext.Identity requireIdentity() {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null || identity.getTenantId() == null
                || identity.getUserId() == null || identity.getUserId().isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return identity;
    }
}
