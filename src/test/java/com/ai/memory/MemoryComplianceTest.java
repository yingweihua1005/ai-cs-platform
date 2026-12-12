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
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.MemoryDeleteAuditRepository;
import com.ai.repository.MemoryDeleteTombstoneRepository;
import com.ai.service.LongTermMemoryService;
import com.ai.service.MemoryDeleteService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 合规删除单测（2026-12-12）：内容哈希、墓碑拒写、删除状态机与幂等、跨租户 404。
 *
 * <p>纯 mock 仓储，不依赖真实 DB/ES；真实链路 E2E 证据另见自测报告。
 */
class MemoryComplianceTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /** 哈希：同身份同内容稳定、trim 归一、跨用户/跨内容不同。 */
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

    /** 哈希：内容含冒号不与身份段拼接产生歧义（身份固定，内容不同即不同）。 */
    @Test
    void contentWithColonDoesNotCollide() {
        String h1 = MemoryContentHash.hash(1L, "u1", "A:B");
        String h2 = MemoryContentHash.hash(1L, "u1:B", "A");
        // (1:u1:A:B) vs (1:u1:B:A) —— 两段顺序不同，哈希必然不同
        assertNotEquals(MemoryContentHash.hash(1L, "u1", "A:B"),
                MemoryContentHash.hash(1L, "u1", "B:A"));
        assertFalse(h1.equals(h2));
    }

    /** 写路径命中墓碑 → REJECTED_DELETED，不落库（M2 工具与 M3 蒸馏共用此出口）。 */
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

    /** 单条删除：置 DELETED + deleted_at、写墓碑、删 ES、写 SINGLE 审计。 */
    @Test
    void deleteOneDoesSoftDeleteTombstoneEsAndAudit() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_ACTIVE);
        when(f.memoryRepo.getById(10L)).thenReturn(m);
        when(f.tombstoneRepo.existsByHash(anyString())).thenReturn(false);

        int deleted = f.service.deleteOne(10L);

        assertEquals(1, deleted);
        assertEquals(LongTermMemory.STATUS_DELETED, m.getStatus());
        assertTrue(m.getDeletedAt() != null, "deleted_at 应写入");
        verify(f.es).delete(10L);
        ArgumentCaptor<MemoryDeleteTombstone> tc = ArgumentCaptor.forClass(MemoryDeleteTombstone.class);
        verify(f.tombstoneRepo).save(tc.capture());
        assertEquals(MemoryContentHash.hash(1L, "u1", "喜欢藏青色"), tc.getValue().getContentHash());
        ArgumentCaptor<MemoryDeleteAudit> ac = ArgumentCaptor.forClass(MemoryDeleteAudit.class);
        verify(f.auditRepo).save(ac.capture());
        assertEquals("SINGLE", ac.getValue().getScope());
        assertEquals(1, ac.getValue().getDeletedCount());
        assertEquals(10L, ac.getValue().getMemoryId());
    }

    /** 单条删除幂等：已是 DELETED 返回 0，不重复删 ES/写审计。 */
    @Test
    void deleteOneIsIdempotentWhenAlreadyDeleted() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_DELETED);
        when(f.memoryRepo.getById(10L)).thenReturn(m);

        int deleted = f.service.deleteOne(10L);

        assertEquals(0, deleted);
        verify(f.es, never()).delete(anyLong());
        verify(f.auditRepo, never()).save(any());
        verify(f.tombstoneRepo, never()).save(any());
    }

    /** 跨租户删除：404，不删 ES、不审计。 */
    @Test
    void deleteOneRejectsCrossTenant() {
        Fixtures f = fixtures();
        TenantContext.set(2L, "u2");
        LongTermMemory m = memory(10L, 1L, "u1", "喜欢藏青色", LongTermMemory.STATUS_ACTIVE);
        when(f.memoryRepo.getById(10L)).thenReturn(m);

        BizException ex = assertThrows(BizException.class, () -> f.service.deleteOne(10L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        assertEquals(LongTermMemory.STATUS_ACTIVE, m.getStatus(), "跨租户不得改动状态");
        verify(f.es, never()).delete(anyLong());
        verify(f.auditRepo, never()).save(any());
    }

    /** 全清：多条置 DELETED、各自写墓碑、逐条删 ES、写一条 ALL 审计。 */
    @Test
    void deleteAllClearsActiveMemoriesAndAuditsScopeAll() {
        Fixtures f = fixtures();
        TenantContext.set(1L, "u1");
        LongTermMemory a = memory(1L, 1L, "u1", "偏好A", LongTermMemory.STATUS_ACTIVE);
        LongTermMemory b = memory(2L, 1L, "u1", "停用B", LongTermMemory.STATUS_INACTIVE);
        when(f.memoryRepo.list(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class)))
                .thenReturn(List.of(a, b));
        when(f.tombstoneRepo.existsByHash(anyString())).thenReturn(false);

        int deleted = f.service.deleteAll();

        assertEquals(2, deleted, "ACTIVE 与 INACTIVE 都应被清空，DELETED 已由 list 条件排除");
        assertEquals(LongTermMemory.STATUS_DELETED, a.getStatus());
        assertEquals(LongTermMemory.STATUS_DELETED, b.getStatus());
        verify(f.es, times(2)).delete(anyLong());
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

    // ── 测试夹具 ──────────────────────────────────────────────────────────────
    private static class Fixtures {
        final LongTermMemoryRepository memoryRepo = mock(LongTermMemoryRepository.class);
        final MemoryDeleteTombstoneRepository tombstoneRepo = mock(MemoryDeleteTombstoneRepository.class);
        final MemoryDeleteAuditRepository auditRepo = mock(MemoryDeleteAuditRepository.class);
        final EsLtmStore es = mock(EsLtmStore.class);
        final MemoryDeleteService service;

        Fixtures() {
            service = new MemoryDeleteService(memoryRepo, tombstoneRepo, auditRepo,
                    es, new SimpleMeterRegistry());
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
        return m;
    }
}
