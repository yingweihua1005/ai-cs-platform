package com.ai.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.service.LongTermMemoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * M2 记忆子系统的纯逻辑单测（PII 过滤 / 身份解析 / 召回 id 编解码）。
 *
 * <p>不依赖 DB/ES/模型，直接验证判定分支；真实链路的 E2E 证据见 test-report-m2.md。
 */
class M2MemoryUnitTest {

    @Test
    void piiPatternsRejectPhoneIdOrderAmount() {
        LongTermMemoryService svc = new LongTermMemoryService(null, null, null, null, null, null);
        assertTrue(svc.containsPii("我的手机号是 13812345678"));
        assertTrue(svc.containsPii("身份证 11010119900101123X"));
        assertTrue(svc.containsPii("订单 ORD-202611-0014 还没发货"));
        assertTrue(svc.containsPii("这单花了 ¥299.00"));
        assertFalse(svc.containsPii("我最喜欢的颜色是藏青色"));
        assertFalse(svc.containsPii("客服团队有五个人"));
        assertFalse(svc.containsPii(null));
    }

    @Test
    void toolIdentityParsesCompositeUserKeyFailClosed() {
        RuntimeContext ok = RuntimeContext.builder().userId("1:zhangsan").sessionId("42").build();
        ToolIdentity id = ToolIdentity.from(ok);
        assertEquals(1L, id.tenantId());
        assertEquals("zhangsan", id.userId());
        assertEquals(42L, id.sessionIdAsLong());

        RuntimeContext bad = RuntimeContext.builder().userId("zhangsan").sessionId("42").build();
        assertThrows(IllegalStateException.class, () -> ToolIdentity.from(bad));
        assertThrows(IllegalStateException.class, () -> ToolIdentity.from(null));
    }

    /**
     * 有效期链路（V12，design §3.2 expires_at TTL 归档）：显式值优先、会话级自动 TTL、稳定记忆永久。
     */
    @Test
    void resolveExpiresAtFollowsTtlSemantics() {
        AiCsProperties.Memory cfg = new AiCsProperties.Memory();
        cfg.setSessionMemoryTtlMs(3_600_000L); // 1 小时

        // 显式 expiresAt 原样采用（调用方最高优先级）
        java.time.LocalDateTime explicit = java.time.LocalDateTime.of(2030, 1, 1, 0, 0);
        assertEquals(explicit, LongTermMemoryService.resolveExpiresAt(explicit, "GLOBAL", "GLOBAL", cfg));

        // 稳定记忆：GLOBAL / MODEL_INFERRED 不设 TTL，永久有效
        assertNull(LongTermMemoryService.resolveExpiresAt(null, "MODEL_INFERRED", "GLOBAL", cfg));

        // 会话级：SESSION_BOUND 或 scope=SESSION 自动赋 TTL，落在 [now, now+TTL] 区间
        java.time.LocalDateTime before = java.time.LocalDateTime.now();
        java.time.LocalDateTime sessionBound =
                LongTermMemoryService.resolveExpiresAt(null, "SESSION_BOUND", "GLOBAL", cfg);
        java.time.LocalDateTime sessionScope =
                LongTermMemoryService.resolveExpiresAt(null, "MODEL_INFERRED", "SESSION", cfg);
        java.time.LocalDateTime after = java.time.LocalDateTime.now().plusHours(1);
        assertTrue(sessionBound.isAfter(before) && !sessionBound.isAfter(after),
                "SESSION_BOUND 应自动赋约 1h 的有效期");
        assertTrue(sessionScope.isAfter(before) && !sessionScope.isAfter(after),
                "scope=SESSION 应自动赋约 1h 的有效期");

        // 超大 TTL 被封顶，防 plusNanos 溢出
        cfg.setSessionMemoryTtlMs(Long.MAX_VALUE);
        java.time.LocalDateTime capped =
                LongTermMemoryService.resolveExpiresAt(null, "SESSION_BOUND", "GLOBAL", cfg);
        assertTrue(capped.isAfter(java.time.LocalDateTime.now().plusDays(29)),
                "TTL 上限 30 天，不应溢出成过去时间");
    }

    /**
     * 更正引用校验：蒸馏产出的 supersedesId 不在候选清单时，下游（SessionDistillationService）应
     * 降级为 null 走普通新增。这里验证 DTO 字段能被 Jackson 正确绑定（模型可能给 null/数字/缺省）。
     */
    @Test
    void distillationMemoryBindsSupersedesId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        com.ai.dto.DistillationResult.Memory withId = mapper.readValue(
                "{\"content\":\"用户偏好详细回答\",\"kind\":\"PREFERENCE\",\"supersedesId\":7}",
                com.ai.dto.DistillationResult.Memory.class);
        assertEquals(7L, withId.getSupersedesId());

        com.ai.dto.DistillationResult.Memory nullId = mapper.readValue(
                "{\"content\":\"用户偏好简洁回答\",\"supersedesId\":null}",
                com.ai.dto.DistillationResult.Memory.class);
        assertNull(nullId.getSupersedesId());

        com.ai.dto.DistillationResult.Memory missing = mapper.readValue(
                "{\"content\":\"一条事实\"}", com.ai.dto.DistillationResult.Memory.class);
        assertNull(missing.getSupersedesId(), "缺字段时归一为 null（无更正关系）");
    }

    @Test
    void recalledIdsCodecRoundTrip() {
        RecalledIdsCodec codec = new RecalledIdsCodec(new ObjectMapper());
        assertNull(codec.encode(null));
        assertNull(codec.encode(List.of()));
        String json = codec.encode(List.of(1L, 5L, 9L));
        assertEquals(List.of(1L, 5L, 9L), codec.decode(json));
        assertTrue(codec.decode(null).isEmpty());
        assertTrue(codec.decode("bad-json").isEmpty());
    }

    /**
     * 回归 Bug2（V12 CAS 版）：补偿 attempt 真实累加、触顶置 FAILED、退避随 attempt 增长。
     *
     * <p>V12 起状态推进走 repository.casUpdateEmbedding（不再改传入实体），
     * 因此本测试用 ArgumentCaptor 断言每次 CAS 写入的 attempts / status / nextRetryAt。
     */
    @Test
    void compensationAttemptsAccumulateAndReset() throws Exception {
        EmbeddingClient embedder = mock(EmbeddingClient.class);
        EsLtmStore es = mock(EsLtmStore.class);
        LongTermMemoryRepository repo = mock(LongTermMemoryRepository.class);
        AiCsProperties props = new AiCsProperties();
        LongTermMemoryService svc = new LongTermMemoryService(
                repo, embedder, es, props, new SimpleMeterRegistry(),
                mock(com.ai.repository.MemoryDeleteTombstoneRepository.class));
        svc.init();

        doThrow(new RuntimeException("embed down")).when(embedder).embed(anyString());
        // CAS 始终成功推进（模拟行未被并发删除）
        doReturn(true).when(repo).casUpdateEmbedding(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                anyString(), org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.nullable(java.time.LocalDateTime.class));

        LongTermMemory m = new LongTermMemory();
        m.setId(1L);
        m.setTenantId(1L);
        m.setUserId("u1");
        m.setContent("用户偏好简洁回答");
        m.setEmbeddingStatus("PENDING");
        m.setVersion(0);

        // 依次跑：4 次失败（attempt 1..4）+ 1 次成功，最后统一断言 CAS 写入序列
        assertFalse(svc.compensate(m, 1));
        assertFalse(svc.compensate(m, 2));
        // 第 3 次（= maxRetries）触顶置 FAILED，nextRetryAt=null（不再自动重试，等人工重放）
        assertFalse(svc.compensate(m, 3));
        // 第 4 次（> maxRetries）仍失败：保持 FAILED，不重复告警（告警分支只在 ==max）
        assertFalse(svc.compensate(m, 4));
        // 转为成功：CAS 写 DONE + attempts=0 + nextRetryAt=null
        doReturn(new float[]{0.1f, 0.2f}).when(embedder).embed(anyString());
        assertTrue(svc.compensate(m, 1));

        org.mockito.ArgumentCaptor<Integer> attempts = org.mockito.ArgumentCaptor.forClass(Integer.class);
        org.mockito.ArgumentCaptor<String> statuses = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<java.time.LocalDateTime> retries =
                org.mockito.ArgumentCaptor.forClass(java.time.LocalDateTime.class);
        verify(repo, org.mockito.Mockito.times(5)).casUpdateEmbedding(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                statuses.capture(), org.mockito.ArgumentMatchers.nullable(String.class),
                attempts.capture(), retries.capture());
        assertEquals(1, attempts.getAllValues().get(0));
        assertEquals(2, attempts.getAllValues().get(1));
        assertEquals("PENDING", statuses.getAllValues().get(0));
        assertEquals("PENDING", statuses.getAllValues().get(1));
        assertTrue(retries.getAllValues().get(1).isAfter(retries.getAllValues().get(0)),
                "attempt 越大退避越久");
        assertEquals("FAILED", statuses.getAllValues().get(2));
        assertNull(retries.getAllValues().get(2), "触顶后不再自动重试，nextRetryAt 清空等人工重放");
        assertEquals("FAILED", statuses.getAllValues().get(3));
        assertEquals("DONE", statuses.getAllValues().get(4));
        assertEquals(0, attempts.getAllValues().get(4), "成功后清零，下次失败从 1 重来");
    }

    /**
     * 删除竞态（codex P0-1）：补偿时 CAS 返回 false（用户已删除/版本冲突），
     * 补偿必须视为"本轮结束"返回 true，且不再尝试回写任何状态。
     */
    @Test
    void compensationCasConflictTreatedAsDone() throws Exception {
        EmbeddingClient embedder = mock(EmbeddingClient.class);
        EsLtmStore es = mock(EsLtmStore.class);
        LongTermMemoryRepository repo = mock(LongTermMemoryRepository.class);
        LongTermMemoryService svc = new LongTermMemoryService(
                repo, embedder, es, new AiCsProperties(), new SimpleMeterRegistry(),
                mock(com.ai.repository.MemoryDeleteTombstoneRepository.class));
        svc.init();
        // embed 成功，但 CAS 失败（行已被并发删除）
        doReturn(new float[]{0.1f}).when(embedder).embed(anyString());
        doReturn(false).when(repo).casUpdateEmbedding(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                anyString(), org.mockito.ArgumentMatchers.nullable(String.class),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.nullable(java.time.LocalDateTime.class));

        LongTermMemory m = new LongTermMemory();
        m.setId(2L);
        m.setTenantId(1L);
        m.setUserId("u1");
        m.setContent("这条已被用户删除");
        m.setEmbeddingStatus("PENDING");
        m.setVersion(0);

        assertTrue(svc.compensate(m, 1), "CAS 冲突视为本轮结束，不无限重试");
        // CAS 冲突后应清理可能刚写入的 ES 派生文档
        org.mockito.Mockito.verify(es).delete(2L);
    }
}
