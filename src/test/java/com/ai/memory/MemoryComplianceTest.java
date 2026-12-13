package com.ai.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.entity.MemoryDeleteAudit;
import com.ai.entity.MemoryDeleteTombstone;
import com.ai.entity.MemoryEsDeleteOutbox;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.MemoryDeleteAuditRepository;
import com.ai.repository.MemoryDeleteTombstoneRepository;
import com.ai.repository.MemoryEsDeleteOutboxRepository;
import com.ai.service.LongTermMemoryService;
import com.ai.service.MemoryDeleteService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 合规删除单测（V12 更新）：内容哈希、墓碑拒写、CAS 软删幂等、删除事务副作用（墓碑/outbox/审计）、跨租户 404。
 *
 * <p>纯 mock 仓储，不依赖真实 DB/ES；真实链路 E2E 证据另见自测报告。
 *
 * <p>V12 变更点：ES 删除从"链路内直删"改为 outbox 入队；软删从 updateById 改为 CAS。
 * 断言随之从 verify(es.delete) 改为 verify(outbox.save)。
 */
class MemoryComplianceTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /**
     * 更正语义（V12）：合法归属 + ACTIVE 旧条 → CAS 停用 + ES 清理，返回 true。
     */
    @Test
    void supersedeDeactivatesOldMemoryAndCleansEs() {
        LongTermMemoryRepository repo = mock(LongTermMemoryRepository.class);
        com.ai.memory.EsLtmStore es = mock(com.ai.memory.EsLtmStore.class);
        LongTermMemoryService svc = new LongTermMemoryService(
                repo, null, es, new AiCsProperties(), new SimpleMeterRegistry(),
                mock(MemoryDeleteTombstoneRepository.class));
        svc.init();

        LongTermMemory old = new LongTermMemory();
        old.setId(5L);
        old.setTenantId(1L);
        old.setUserId("u1");
        old.setStatus(LongTermMemory.STATUS_ACTIVE);
        old.setVersion(2);
        doReturn(old).when(repo).getById(5L);
        doReturn(true).when(repo).casDeactivate(5L, 2);

        assertTrue(svc.supersede(5L, 1L, "u1"));
        verify(repo).casDeactivate(5L, 2);
        verify(es).delete(5L);
    }

    /**
     * 更正语义安全边界：跨用户/已删/不存在/ CAS 冲突一律返回 false，绝不误停用他人记忆。
     */
    @Test
    void supersedeRejectsCrossUserDeletedAndCasMiss() {
        LongTermMemoryRepository repo = mock(LongTermMemoryRepository.class);
        com.ai.memory.EsLtmStore es = mock(com.ai.memory.EsLtmStore.class);
        LongTermMemoryService svc = new LongTermMemoryService(
                repo, null, es, new AiCsProperties(), new SimpleMeterRegistry(),
                mock(MemoryDeleteTombstoneRepository.class));
        svc.init();

        // 跨用户：旧条属于 u2，当前身份 u1 → 拒绝，不触发 CAS/ES
        LongTermMemory otherUser = new LongTermMemory();
        otherUser.setId(6L);
        otherUser.setTenantId(1L);
        otherUser.setUserId("u2");
        otherUser.setStatus(LongTermMemory.STATUS_ACTIVE);
        otherUser.setVersion(0);
        doReturn(otherUser).when(repo).getById(6L);
        assertFalse(svc.supersede(6L, 1L, "u1"));
        verify(repo, never()).casDeactivate(anyLong(), org.mockito.ArgumentMatchers.anyInt());

        // 已删除：DELETED 状态不得再被更正停用
        LongTermMemory deleted = new LongTermMemory();
        deleted.setId(7L);
        deleted.setTenantId(1L);
        deleted.setUserId("u1");
        deleted.setStatus(LongTermMemory.STATUS_DELETED);
        deleted.setVersion(0);
        doReturn(deleted).when(repo).getById(7L);
        assertFalse(svc.supersede(7L, 1L, "u1"));

        // CAS 冲突：版本已变（并发），返回 false 且不删 ES
        LongTermMemory stale = new LongTermMemory();
        stale.setId(8L);
        stale.setTenantId(1L);
        stale.setUserId("u1");
        stale.setStatus(LongTermMemory.STATUS_ACTIVE);
        stale.setVersion(1);
        doReturn(stale).when(repo).getById(8L);
        doReturn(false).when(repo).casDeactivate(8L, 1);
        assertFalse(svc.supersede(8L, 1L, "u1"));
        verify(es, never()).delete(8L);
    }

    @Test
    void contentHashIsStableAndIdentityScoped() {
        String h1 = MemoryContentHash.hash(1L, "zhangsan", "  喜欢藏青色  ");
        String h2 = MemoryContentHash.hash(1L, "zhangsan", "喜欢藏青色");
        assertEquals(h1, h2, "trim 后应归一到同一哈希");
        assertEquals(64, h1.length());
        assertNotEquals(h1, MemoryContentHash.hash(1L, "lisi", "喜欢藏青色"), "跨用户必须隔离");
        assertNotEquals(h1, MemoryContentHash.hash(2L, "zhangsan", "喜欢藏青色"), "跨租户必须隔离");
        assertNotEquals(h1, MemoryContentHash.hash(1L, "zhangsan", "喜欢深蓝色"));
    }

    /** 哈希：两段顺序不同不碰撞。 */
    @Test
    void contentWithColonDoesNotCollide() {
        assertNotEquals(MemoryContentHash.hash(1L, "u1", "A:B"),
                MemoryContentHash.hash(1L, "u1", "B:A"));
    }

    /** 写路径命中墓碑 → REJECTED_DELETED，不落库。 */
    @Test
    void saveRejectsWhenTombstoneHit() {
        LongTermMemoryRepository repo = mock(LongTermMemoryRepository.class);
        MemoryDeleteTombstoneRepository tombstone = mock(MemoryDeleteTombstoneRepository.class);
        EmbeddingClient embedder = mock(EmbeddingClient.class);
        EsLtmStore es = mock(EsLtmStore.class);
        LongTermMemoryService svc = new LongTermMemoryService(
                repo, embedder, es, new AiCsProperties(), new SimpleMeterRegistry(), tombstone);
        svc.init();
        when(tombstone.existsByHash(anyString())).thenReturn(true);

        LongTermMemoryService.WriteResult result = svc.save(1L, "u1", "喜欢藏青色", "DISTILL", null);

        assertEquals(LongTermMemoryService.WriteResult.REJECTED_DELETED, result);
        verify(repo, never()).save(any(LongTermMemory.class));
    }

    /** 单条删除：CAS 置 DELETED + 墓碑 + ES 删除 outbox + SINGLE 审计。 */
    @Test
    void deleteOneDoesCasSoftDeleteTombstoneEnqueueAndAudit() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_ACTIVE);
        when(f.memoryRepo.getById(10L)).thenReturn(m);
        when(f.memoryRepo.casSoftDelete(anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                any(LocalDateTime.class))).thenReturn(true);
        when(f.tombstoneRepo.existsByHash(anyString())).thenReturn(false);

        int deleted = f.service.deleteOne(10L);

        assertEquals(1, deleted);
        verify(f.memoryRepo).casSoftDelete(anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                any(LocalDateTime.class));
        ArgumentCaptor<MemoryDeleteTombstone> tc = ArgumentCaptor.forClass(MemoryDeleteTombstone.class);
        verify(f.tombstoneRepo).save(tc.capture());
        assertEquals(MemoryContentHash.hash(1L, "u1", "喜欢藏青色"), tc.getValue().getContentHash());
        ArgumentCaptor<MemoryEsDeleteOutbox> oc = ArgumentCaptor.forClass(MemoryEsDeleteOutbox.class);
        verify(f.outboxRepo).save(oc.capture());
        assertEquals(10L, oc.getValue().getMemoryId());
        assertEquals(MemoryEsDeleteOutbox.STATUS_PENDING, oc.getValue().getStatus());
        ArgumentCaptor<MemoryDeleteAudit> ac = ArgumentCaptor.forClass(MemoryDeleteAudit.class);
        verify(f.auditRepo).save(ac.capture());
        assertEquals("SINGLE", ac.getValue().getScope());
        assertEquals(1, ac.getValue().getDeletedCount());
        assertEquals(10L, ac.getValue().getMemoryId());
    }

    /**
     * 删除竞态（codex P0-1）：CAS 返回 false（并发已删/版本冲突）时不写墓碑、不入队、不写审计。
     */
    @Test
    void deleteOneCasConflictSkipsSideEffects() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_ACTIVE);
        when(f.memoryRepo.getById(10L)).thenReturn(m);
        doReturn(false).when(f.memoryRepo).casSoftDelete(anyLong(),
                org.mockito.ArgumentMatchers.anyInt(), any(LocalDateTime.class));

        int deleted = f.service.deleteOne(10L);

        assertEquals(0, deleted);
        verify(f.tombstoneRepo, never()).save(any());
        verify(f.outboxRepo, never()).save(any());
        verify(f.auditRepo, never()).save(any());
    }

    /** 单条删除幂等：已是 DELETED 返回 0，不重复任何副作用。 */
    @Test
    void deleteOneIsIdempotentWhenAlreadyDeleted() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_DELETED);
        when(f.memoryRepo.getById(10L)).thenReturn(m);

        int deleted = f.service.deleteOne(10L);

        assertEquals(0, deleted);
        verify(f.memoryRepo, never()).casSoftDelete(anyLong(),
                org.mockito.ArgumentMatchers.anyInt(), any(LocalDateTime.class));
        verify(f.auditRepo, never()).save(any());
        verify(f.tombstoneRepo, never()).save(any());
        verify(f.outboxRepo, never()).save(any());
    }

    /** 跨租户删除：404，不改状态、不写任何副作用。 */
    @Test
    void deleteOneRejectsCrossTenant() {
        Fixtures f = fixtures();
        TenantContext.set(2L, "u2");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_ACTIVE);
        when(f.memoryRepo.getById(10L)).thenReturn(m);

        BizException ex = assertThrows(BizException.class, () -> f.service.deleteOne(10L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        assertEquals(LongTermMemory.STATUS_ACTIVE, m.getStatus(), "跨租户不得改动状态");
        verify(f.outboxRepo, never()).save(any());
        verify(f.auditRepo, never()).save(any());
    }

    /** 全清：多条 CAS 置 DELETED、各自墓碑+入队、写一条 ALL 审计。 */
    @Test
    void deleteAllClearsActiveMemoriesAndAuditsScopeAll() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory a = memory(1L, 1L, "u1", "偏好A", LongTermMemory.STATUS_ACTIVE);
        LongTermMemory b = memory(2L, 1L, "u1", "停用B", LongTermMemory.STATUS_INACTIVE);
        when(f.memoryRepo.list(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class)))
                .thenReturn(List.of(a, b));
        when(f.memoryRepo.casSoftDelete(anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                any(LocalDateTime.class))).thenReturn(true);
        when(f.tombstoneRepo.existsByHash(anyString())).thenReturn(false);

        int deleted = f.service.deleteAll();

        assertEquals(2, deleted, "ACTIVE 与 INACTIVE 都应被清空，DELETED 已由 list 条件排除");
        verify(f.outboxRepo, times(2)).save(any(MemoryEsDeleteOutbox.class));
        verify(f.tombstoneRepo, times(2)).save(any(MemoryDeleteTombstone.class));
        ArgumentCaptor<MemoryDeleteAudit> ac = ArgumentCaptor.forClass(MemoryDeleteAudit.class);
        verify(f.auditRepo).save(ac.capture());
        assertEquals("ALL", ac.getValue().getScope());
        assertEquals(2, ac.getValue().getDeletedCount());
        assertEquals(null, ac.getValue().getMemoryId());
    }

    /** 无身份 fail-closed：401，不删任何数据。 */
    @Test
    void deleteRequiresIdentityFailClosed() {
        Fixtures f = fixtures();
        TenantContext.clear();
        BizException ex = assertThrows(BizException.class, () -> f.service.deleteAll());
        assertEquals(ErrorCode.UNAUTHORIZED, ex.getErrorCode());
        verify(f.memoryRepo, never()).list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        verify(f.auditRepo, never()).save(any());
    }

    /** 构造一组 mock 夹具（每个测试独立，避免 stub 互相污染）。 */
    private static Fixtures fixtures() {
        return new Fixtures();
    }

    private static class Fixtures {
        final LongTermMemoryRepository memoryRepo = mock(LongTermMemoryRepository.class);
        final MemoryDeleteTombstoneRepository tombstoneRepo = mock(MemoryDeleteTombstoneRepository.class);
        final MemoryDeleteAuditRepository auditRepo = mock(MemoryDeleteAuditRepository.class);
        final MemoryEsDeleteOutboxRepository outboxRepo = mock(MemoryEsDeleteOutboxRepository.class);
        final MemoryDeleteService service;

        Fixtures() {
            service = new MemoryDeleteService(memoryRepo, tombstoneRepo, auditRepo,
                    outboxRepo, new SimpleMeterRegistry());
            service.init();
        }
    }

    private static LongTermMemory memory(long id, long tenantId, String userId,
                                         String content, String status) {
        LongTermMemory m = new LongTermMemory();
        m.setId(id);
        m.setTenantId(tenantId);
        m.setUserId(userId);
        m.setContent(content);
        m.setStatus(status);
        m.setVersion(0);
        return m;
    }
}
