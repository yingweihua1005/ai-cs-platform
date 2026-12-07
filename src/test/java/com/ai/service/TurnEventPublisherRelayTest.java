package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.dto.TurnEvent;
import com.ai.repository.TurnEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * TurnEventPublisher 渠道回传出口测试：验证「唯一出口触发 + 异常隔离 + 无实现降级」。
 *
 * <p>纯 Mock：聚焦 core 与渠道层的解耦契约——发布事件时必调 TurnEventRelay，
 * 单个渠道实现抛异常不阻断轮次主链路，无渠道实现（ObjectProvider 空流）正常发布。
 *
 * @author ai-cs-platform
 */
class TurnEventPublisherRelayTest {

    private static final long TURN_ID = 990200L;
    private static final Long TENANT_ID = 1L;

    private StringRedisTemplate redisTemplate;
    private TurnEventRepository repository;
    private ObjectMapper objectMapper;
    private ObjectProvider<TurnEventRelay> provider;
    private TurnEventRelay relay;
    private TurnEventPublisher publisher;

    /**
     * 每个用例前重建 Mock：模拟 Redis INCR 自增、无渠道异常地装配 publisher。
     */
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L);
        repository = mock(TurnEventRepository.class);
        objectMapper = new ObjectMapper();
        relay = mock(TurnEventRelay.class);
        provider = mock(ObjectProvider.class);
        publisher = new TurnEventPublisher(redisTemplate, repository, objectMapper, provider);
    }

    /**
     * 测试：publish 一条 delta 后，唯一出口把 turnId/type/payload 透传给渠道实现。
     */
    @Test
    @DisplayName("publish 触发渠道 relay，参数透传")
    void publishTriggersRelay() {
        when(provider.orderedStream()).thenAnswer(inv -> Stream.of(relay));
        TurnEvent event = publisher.publish(TURN_ID, TENANT_ID, "delta", "你好");
        assertEquals(TURN_ID, event.getTurnId());
        ArgumentCaptor<Long> turnId = ArgumentCaptor.forClass(Long.class);
        verify(relay).relay(turnId.capture(), eq("delta"), eq("你好"));
        assertEquals(TURN_ID, turnId.getValue());
    }

    /**
     * 测试：渠道实现抛异常时被 publisher 吞掉，publish 正常返回（SSE/DB 已送达不受影响）。
     */
    @Test
    @DisplayName("渠道 relay 异常不阻断主链路")
    void relayExceptionDoesNotBreakPublish() {
        doThrow(new RuntimeException("渠道故障")).when(relay).relay(any(Long.class), anyString(), anyString());
        when(provider.orderedStream()).thenAnswer(inv -> Stream.of(relay));
        TurnEvent event = publisher.publish(TURN_ID, TENANT_ID, "terminal", "{\"status\":\"SUCCEEDED\"}");
        assertEquals(TURN_ID, event.getTurnId());
        verify(relay).relay(TURN_ID, "terminal", "{\"status\":\"SUCCEEDED\"}");
    }

    /**
     * 测试：无任何渠道实现（ObjectProvider 空流）时 publish 照常完成（纯 Web 部署降级）。
     */
    @Test
    @DisplayName("无渠道实现时正常发布")
    void noRelayImplementation() {
        when(provider.orderedStream()).thenAnswer(inv -> Stream.empty());
        TurnEvent event = publisher.publish(TURN_ID, TENANT_ID, "status", "RUNNING");
        assertEquals(TURN_ID, event.getTurnId());
        verify(redisTemplate).convertAndSend(anyString(), anyString());
    }

    /**
     * 测试：多渠道实现时逐个调用（当前企微，未来飞书/钉钉），一个失败不影响另一个。
     */
    @Test
    @DisplayName("多渠道实现逐个调用，单实现异常不影响其他")
    void multipleRelays() {
        TurnEventRelay broken = mock(TurnEventRelay.class);
        doThrow(new RuntimeException("坏渠道")).when(broken).relay(any(Long.class), anyString(), anyString());
        when(provider.orderedStream()).thenAnswer(inv -> Stream.of(broken, relay));
        publisher.publish(TURN_ID, TENANT_ID, "delta", "内容");
        verify(broken).relay(TURN_ID, "delta", "内容");
        verify(relay).relay(TURN_ID, "delta", "内容");
    }
}
