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
     * 回归 Bug2：补偿 attempt 此前固定传 1，attempt>=maxRetries 永假，FAILED 与告警失效。
     * 这里验证带真实 attempt 的状态机：失败累加、触顶置 FAILED、成功后清零重来。
     */
    @Test
    void compensationAttemptsAccumulateAndReset() throws Exception {
        // 用轻量 mock 构造补偿链路：embed 抛异常模拟失败，repository 用 mock 避免真实 DB
        EmbeddingClient embedder = mock(EmbeddingClient.class);
        EsLtmStore es = mock(EsLtmStore.class);
        LongTermMemoryRepository repo = mock(LongTermMemoryRepository.class);
        AiCsProperties props = new AiCsProperties();
        // 只需 embeddingModel 字段，其他走默认；maxRetries 默认已是 3
        LongTermMemoryService svc = new LongTermMemoryService(
                repo, embedder, es, props, new SimpleMeterRegistry(),
                mock(com.ai.repository.MemoryDeleteTombstoneRepository.class));
        svc.init();

        doThrow(new RuntimeException("embed down")).when(embedder).embed(anyString());

        LongTermMemory m = new LongTermMemory();
        m.setId(1L);
        m.setTenantId(1L);
        m.setUserId("u1");
        m.setContent("用户偏好简洁回答");
        m.setEmbeddingStatus("PENDING");

        // 第 1、2 次失败：未触顶，状态仍 PENDING，但计数逐次累加并回写
        assertFalse(svc.compensate(m, 1));
        assertEquals(1, m.getEmbeddingAttempts());
        assertEquals("PENDING", m.getEmbeddingStatus());
        assertFalse(svc.compensate(m, 2));
        assertEquals(2, m.getEmbeddingAttempts());
        assertEquals("PENDING", m.getEmbeddingStatus());

        // 第 3 次（= maxRetries）失败：触顶置 FAILED，计数为 3
        assertFalse(svc.compensate(m, 3));
        assertEquals(3, m.getEmbeddingAttempts());
        assertEquals("FAILED", m.getEmbeddingStatus());

        // 第 4 次（> maxRetries）仍失败：保持 FAILED，计数继续累加但不重复告警（告警分支只在 ==max）
        assertFalse(svc.compensate(m, 4));
        assertEquals(4, m.getEmbeddingAttempts());
        assertEquals("FAILED", m.getEmbeddingStatus());

        // 转为成功：embed/upsert 正常，置 DONE 且计数清零，下次再失败从 1 重新累计
        // 用 doReturn 覆盖前面的 doThrow（when(...) 会触发真实调用，这里必须是 doReturn 形式）
        doReturn(new float[]{0.1f, 0.2f}).when(embedder).embed(anyString());
        assertTrue(svc.compensate(m, 1));
        assertEquals("DONE", m.getEmbeddingStatus());
        assertEquals(0, m.getEmbeddingAttempts());
    }
}
