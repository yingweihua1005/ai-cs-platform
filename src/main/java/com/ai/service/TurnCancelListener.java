package com.ai.service;

import com.ai.agent.RunningTurnRegistry;
import com.ai.common.RedisKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;

/**
 * 轮次取消广播监听器（tasks 2.10）：订阅固定取消频道，收到信号后触发本进程的 SDK 中断。
 *
 * <p><b>跨实例链路</b>：任意 Pod 的 cancel 端点广播消息 → 所有 Pod 的本监听器都收到 →
 * 只有<b>正在执行该 turnId 的 Pod</b>（{@link RunningTurnRegistry} 命中）会真正调 SDK 中断；
 * 其它 Pod 收到后查不到句柄，静默忽略。这解决了"取消请求打到 B、执行在 A"的核心难题。
 *
 * <p><b>双通道</b>：Pub/Sub 是即时通道（at-most-once，可能丢），执行方事件循环还会
 * 轮询 Redis 取消标志（{@link TurnCancelService#isCancelled(long)}）兜底——即使本监听器
 * 没收到消息，轮询也会发现标志并触发中断。
 *
 * <p><b>消息格式</b>：JSON，含 turnId/tenantId/userId/sessionId。只用到 turnId 定位句柄，
 * 其余字段留给诊断与未来扩展。解析失败只记 WARN（不抛出，避免拖垮订阅容器）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnCancelListener implements MessageListener {

    private final RedisMessageListenerContainer listenerContainer;
    private final RunningTurnRegistry runningTurnRegistry;
    private final ObjectMapper objectMapper;

    /**
     * 启动时订阅固定取消频道。
     *
     * <p>用固定频道（非按 turnId 分片）：所有执行 Pod 都订阅同一个频道，
     * 靠消息体里的 turnId 过滤——避免为每个轮次动态注册/注销订阅（那有竞态且频道数膨胀）。
     */
    @PostConstruct
    public void subscribe() {
        listenerContainer.addMessageListener(this, new ChannelTopic(RedisKeys.TURN_CANCEL_CHANNEL));
        log.info("轮次取消监听器已订阅频道：{}", RedisKeys.TURN_CANCEL_CHANNEL);
    }

    /**
     * Redis 消息回调：解析 turnId → 触发本进程内该轮次的 SDK 中断。
     *
     * <p>在 Redis 订阅线程执行，不阻塞请求线程。中断本身是置标志（协作式），开销极小。
     * 未命中句柄是正常情况（本 Pod 不执行该轮次），不记 WARN 以免噪音。
     *
     * @param message   Redis 原始消息（body 为 JSON 字节）
     * @param pattern   channel topic（固定频道，本实现不使用）
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String body = new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
            JsonNode json = objectMapper.readTree(body);
            long turnId = json.path("turnId").asLong();
            if (turnId <= 0) {
                log.warn("取消广播消息缺少有效 turnId：{}", body);
                return;
            }
            boolean hit = runningTurnRegistry.interrupt(turnId);
            log.info("取消广播已处理：turnId={} 本Pod命中={}", turnId, hit);
        } catch (Exception e) {
            // 单条消息解析失败不影响订阅容器（容器另有 errorHandler 兜底）
            log.warn("取消广播消息解析失败：err={}", e.getClass().getSimpleName());
        }
    }
}
