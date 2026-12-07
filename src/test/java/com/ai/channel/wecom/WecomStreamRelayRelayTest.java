package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * WecomStreamRelay.relay 渠道路由测试：验证断桥修复后事件能从 core 正确进入企微频道。
 *
 * <p>纯 Mock（不启 Spring/Redis）：聚焦 relay 的四条决策——类型过滤（status 跳过）、
 * 渠道隔离（无 turnId 映射=非企微 turn 跳过）、botId 缺失降级、正常转发到正确频道。
 * 真实 Redis 落映射 + 跨实例推送由 {@code TurnEventPublisherRelayTest} 与实际双实例验证覆盖。
 *
 * @author ai-cs-platform
 */
class WecomStreamRelayRelayTest {

    private static final long TURN_ID = 990100L;
    private static final String BOT_ID = "bot-relay-test";
    private static final String CHANNEL = "aics:channel:stream:" + BOT_ID;

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private ObjectMapper objectMapper;
    private WecomStreamRelay relay;

    /**
     * 每个用例前重建 Mock 与被测对象：注入 botId 供给器替身（返回固定 BOT_ID）。
     */
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        objectMapper = new ObjectMapper();
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        relay = new WecomStreamRelay(redisTemplate, objectMapper);
        relay.setPropertiesSupplier(new WecomPropertiesSupplier(null) {
            @Override
            public String botId() {
                return BOT_ID;
            }
        });
    }

    /**
     * 测试：企微 turn（映射存在）+ delta 事件 → 转发到企微频道，载荷含 turnId/type/content。
     */
    @Test
    @DisplayName("企微 turn 的 delta 转发到 aics:channel:stream:{botId}")
    void relayWecomDelta() throws Exception {
        stubMappingPresent();
        relay.relay(TURN_ID, "delta", "你好");
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq(CHANNEL), payload.capture());
        com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(payload.getValue());
        assertEquals(TURN_ID, node.get("turnId").asLong());
        assertEquals("delta", node.get("type").asText());
        assertEquals("你好", node.get("content").asText());
    }

    /**
     * 测试：status 事件被类型过滤跳过（SSE 内部状态帧对企微无意义）。
     */
    @Test
    @DisplayName("status 类型不转发")
    void skipStatus() {
        stubMappingPresent();
        relay.relay(TURN_ID, "status", "RUNNING");
        verify(redisTemplate, never()).convertAndSend(anyString(), anyString());
    }

    /**
     * 测试：turnId 映射不存在（网页 turn / 映射过期）→ 渠道隔离跳过，不错推。
     */
    @Test
    @DisplayName("非企微 turn（无映射）不转发")
    void skipNonWecomTurn() {
        when(valueOps.get(eq(com.ai.common.RedisKeys.turnChannelMap(TURN_ID)))).thenReturn(null);
        relay.relay(TURN_ID, "delta", "不应推送");
        verify(redisTemplate, never()).convertAndSend(anyString(), anyString());
    }

    /**
     * 测试：terminal 事件同样转发（收口帧），保证 pusher 能 finish=true 收口。
     */
    @Test
    @DisplayName("terminal 事件转发")
    void relayTerminal() {
        stubMappingPresent();
        relay.relay(TURN_ID, "terminal", "{\"status\":\"SUCCEEDED\"}");
        verify(redisTemplate).convertAndSend(eq(CHANNEL), anyString());
    }

    /**
     * 测试：botId 供给器未注入时明确放弃，不用空 botId 发到错误频道。
     */
    @Test
    @DisplayName("botId 缺失时放弃转发")
    void skipWhenBotIdMissing() {
        stubMappingPresent();
        WecomStreamRelay noBotRelay = new WecomStreamRelay(redisTemplate, objectMapper);
        noBotRelay.relay(TURN_ID, "delta", "x");
        verify(redisTemplate, never()).convertAndSend(anyString(), anyString());
    }

    /**
     * 为指定 turnId 桩一个存在的渠道上下文映射（JSON），使 relay 判定为企微 turn。
     */
    private void stubMappingPresent() {
        try {
            String ctx = objectMapper.writeValueAsString(
                    new WecomStreamRelay.ChannelContext("req-1", "", "single", "u-1", 1L));
            when(valueOps.get(eq(com.ai.common.RedisKeys.turnChannelMap(TURN_ID)))).thenReturn(ctx);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
