package com.ai.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import com.ai.service.LongTermMemoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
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
        LongTermMemoryService svc = new LongTermMemoryService(null, null, null, null, null);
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
}
