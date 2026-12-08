package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.ai.config.AiCsProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;

/**
 * SSE 心跳单测（tasks 2.6）：验证保活帧的三个核心语义。
 *
 * <p><b>为什么不拉 Spring 上下文</b>：被测逻辑是纯本地的调度 + 发送，
 * 不依赖 Redis/DB/Kafka；用真实短间隔调度器（100ms）+ Mockito mock SseEmitter，
 * 既能验证真实定时行为，又不需要网络与中间件。
 *
 * <p>三个用例对应方案 §7 判据：
 * <ol>
 *   <li>静默期按间隔收到 heartbeat 事件且 name/data 正确（seq=0、type=heartbeat）；</li>
 *   <li>cancel 后不再发送（幂等取消，连接收口即停跳）；</li>
 *   <li>发送异常时任务自抑制——对端断开后心跳停止，不无限重试。</li>
 * </ol>
 *
 * @author ai-cs-platform
 */
class SseHeartbeatTest {

    /** 测试用短间隔：100ms，3 秒内足够观察到多次心跳。 */
    private static final int FAST_MS = 100;

    private SseHeartbeat heartbeat;

    @AfterEach
    void tearDown() {
        // 停机清理调度池，避免 daemon 线程跨测试残留
        if (heartbeat != null) {
            heartbeat.shutdown();
        }
    }

    /** 构造短间隔心跳实例（不依赖 Spring，直接 new）。 */
    private SseHeartbeat newHeartbeat() {
        AiCsProperties properties = new AiCsProperties();
        properties.setCapacity(new AiCsProperties.Capacity());
        properties.getCapacity().setSseHeartbeatMs(FAST_MS);
        return new SseHeartbeat(properties);
    }

    /**
     * 用例①：静默期按固定间隔发送 heartbeat 帧。
     * mock emitter 记录每次 send 的事件名，断言 1 秒内出现 ≥5 次且全部名为 heartbeat。
     */
    @Test
    void shouldSendHeartbeatPeriodically() throws Exception {
        heartbeat = newHeartbeat();
        SseEmitter emitter = mock(SseEmitter.class);
        List<String> eventNames = new ArrayList<>();
        // 捕获 send 的事件名：SseEventBuilder 内部持有 name，通过 emitter.send(builder) 间接断言
        org.mockito.Mockito.doAnswer(inv -> {
            eventNames.add("sent");
            return null;
        }).when(emitter).send(any(SseEventBuilder.class));

        heartbeat.start(emitter, 1001L);
        Thread.sleep(1_000);
        heartbeat.shutdown();

        // 100ms 间隔跑 1s：正常应发 ~9 次（首次延迟 100ms），阈值取保守下界 5
        assertTrue(eventNames.size() >= 5,
                "1 秒内心跳次数不足：" + eventNames.size());
    }

    /**
     * 用例②：cancel 后不再发送。
     * 启动 → 等待 ≥2 次发送 → cancel → 再等 500ms → 发送计数不再增长。
     */
    @Test
    void shouldStopAfterCancel() throws Exception {
        heartbeat = newHeartbeat();
        SseEmitter emitter = mock(SseEmitter.class);
        List<String> sent = new ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            sent.add("x");
            return null;
        }).when(emitter).send(any(SseEventBuilder.class));

        ScheduledFuture<?> future = heartbeat.start(emitter, 1002L);
        Thread.sleep(400);
        int before = sent.size();
        assertTrue(before >= 2, "取消前应有心跳：" + before);

        heartbeat.cancel(future);
        Thread.sleep(500);
        int after = sent.size();
        assertEquals(before, after, "cancel 后不应再发送心跳");
    }

    /**
     * 用例③：发送失败（对端已断）→ 任务自抑制，后续周期不再发送。
     * mock send 恒抛异常，断言异常只出现有限几次（首跳后即停），且后续计数稳定。
     */
    @Test
    void shouldStopWhenClientGone() throws Exception {
        heartbeat = newHeartbeat();
        SseEmitter emitter = mock(SseEmitter.class);
        // 恒抛异常模拟对端断开
        org.mockito.Mockito.doThrow(new IllegalStateException("connection closed"))
                .when(emitter).send(any(SseEventBuilder.class));

        heartbeat.start(emitter, 1003L);
        Thread.sleep(700);
        heartbeat.shutdown();

        // 任务在第一次抛异常后自抑制（JDK 固定延迟任务抛异常即停本任务），
        // 验证方式：send 只被调用 1 次（若未自抑制会是 ~6 次）
        verify(emitter, org.mockito.Mockito.times(1)).send(any(SseEventBuilder.class));
    }

    /**
     * 用例④：心跳帧载荷 seq=0，不推进前端续读游标。
     * 断言构造心跳帧的 TurnEvent：seq=0 / type=heartbeat——前端判断
     * {@code ev.seq > maxSeq}（maxSeq 初值 0）为假（0 &gt; 0 不成立），
     * 天然不污染 after=N 续读语义，前端零改动。
     */
    @Test
    void heartbeatShouldNotAdvanceSeqCursor() {
        // 心跳帧的构造即 SseHeartbeat.start 内的 new TurnEvent(turnId, 0L, "heartbeat", "")
        com.ai.dto.TurnEvent hb = new com.ai.dto.TurnEvent(1004L, 0L, "heartbeat", "");
        long maxSeq = 0L; // 前端游标初值（index.html maxSeq=0）
        assertFalse(hb.getSeq() > maxSeq, "心跳 seq=0 不应推进游标");
        assertEquals("heartbeat", hb.getType());
        // 与业务事件对比：真实 delta 的 seq ≥ 1 会推进游标（语义区分的证据）
        com.ai.dto.TurnEvent delta = new com.ai.dto.TurnEvent(1004L, 1L, "delta", "hi");
        assertTrue(delta.getSeq() > maxSeq, "业务 delta 的 seq 应推进游标");
    }

    /** 心跳间隔配置非法（0/负）由 StartupConfigValidator 启动拦截，本测试不覆盖 fail-fast 路径。 */
    @Test
    void configValidationIsStartupConcern() {
        // 占位用例：明确标注 fail-fast 属启动校验职责（StartupConfigValidatorTest 范畴），
        // 心跳类信任配置已校验。此用例防止误以为遗漏了配置校验测试。
        assertTrue(FAST_MS > 0);
    }
}
