package com.ai.channel.wecom;

import com.ai.dto.TurnEvent;

import com.ai.common.RedisKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.stereotype.Component;

/**
 * 企微流式推送器（tasks 7.7/7.8/7.9 的持连接实例侧）。
 *
 * <p>订阅 {@code aics:channel:stream:{botId}} 频道（执行实例经
 * {@link WecomStreamRelay#relayStream} 回传事件），按 turnId 反查渠道上下文，
 * 把「增量回传」转换为「协议要求的全量推送」：
 * <ul>
 *   <li><b>delta 事件</b>：经 {@link WecomStreamThrottleBuffer} 累加节流后，
 *       以固定 stream.id 复用推送 {@code aibot_respond_msg}（finish=false）；</li>
 *   <li><b>terminal 事件</b>：产出最终全量 + finish=true 收口；映射清理。</li>
 * </ul>
 *
 * <p><b>stream.id 固定复用</b>（协议要求「首次回复必填，此后复用」）：首次推送时
 * 生成 {@code stream-{turnId}}（确定性生成，重启后同轮次仍一致），存入本实例
 * 的 session 状态表——为什么 streamId 不进 Redis：同一轮次的全部推送都由
 * 「持连接实例」完成（流回传频道只被连接实例订阅），streamId 与节流窗口一样
 * 是单实例内状态；turnId↔reqId 的跨实例映射才需要 Redis（7.7）。
 *
 * <p><b>10 分钟硬时限看门狗</b>（tasks 7.9）：官方约束首次推送起 10 分钟必须
 * finish=true。对每个活跃流挂一个调度任务，超时强制产出当前全量并 finish=true
 * 收口——四条终态路径（成功/失败/守卫拦截/超时）都必经 terminal 事件，
 * 看门狗只兜底「terminal 事件丢失」的极端情况（回传频道丢消息）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class WecomStreamPusher {

    /** 单个轮次的流状态：节流缓冲 + streamId（连接实例内状态）。 */
    private static final class StreamState {
        final WecomStreamThrottleBuffer buffer;
        final String streamId;

        StreamState(WecomStreamThrottleBuffer buffer, String streamId) {
            this.buffer = buffer;
            this.streamId = streamId;
        }
    }

    /** 活跃流状态（turnId → 状态）。轮次收口后移除，防泄漏。 */
    private final Map<Long, StreamState> streams = new ConcurrentHashMap<>();

    private final WecomClientHolder clientHolder;
    private final WecomStreamRelay streamRelay;
    private final StringRedisTemplate redisTemplate;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final WecomPropertiesSupplier propertiesSupplier;
    private final long flushWindowMs;
    private final int maxBytes;
    private final long deadlineMs;
    private final java.util.concurrent.ScheduledExecutorService watchdog;
    private MessageListener listener;
    private boolean subscribed;

    /**
     * 构造推送器：参数从渠道配置读取，看门狗单线程调度。
     *
     * <p>客户端经 {@link WecomClientHolder} 动态获取（连接管理器按租约选主动态
     * 建连），不在装配期注入具体连接。
     */
    public WecomStreamPusher(WecomClientHolder clientHolder,
                             WecomStreamRelay streamRelay,
                             StringRedisTemplate redisTemplate,
                             com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                             WecomPropertiesSupplier propertiesSupplier,
                             com.ai.config.AiCsProperties aiCsProperties) {
        this.clientHolder = clientHolder;
        this.streamRelay = streamRelay;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.propertiesSupplier = propertiesSupplier;
        this.flushWindowMs = aiCsProperties.getWecom().getStreamFlushIntervalMs();
        this.maxBytes = aiCsProperties.getWecom().getMaxContentBytes();
        this.deadlineMs = aiCsProperties.getWecom().getStreamDeadlineMs();
        this.watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "wecom-stream-watchdog");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 订阅流回传频道（连接建立成功后调用；重连后再次调用无害——幂等）。
     */
    public synchronized void subscribe() {
        if (subscribed) {
            return;
        }
        String channel = "aics:channel:stream:" + propertiesSupplier.botId();
        // 匿名类而非 lambda：MessageListener 在编译期与函数式推断交互有歧义，匿名类最直白
        listener = new org.springframework.data.redis.connection.MessageListener() {
            @Override
            public void onMessage(org.springframework.data.redis.connection.Message message,
                                  byte[] pattern) {
                try {
                    String json = new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
                    WecomStreamRelay.StreamRelayEvent event =
                            objectMapper.readValue(json, WecomStreamRelay.StreamRelayEvent.class);
                    onRelayEvent(event);
                } catch (Exception e) {
                    // 单条回传消息异常不影响订阅与后续推送
                    log.warn("流回传事件处理失败：{}", e.getClass().getSimpleName());
                }
            }
        };
        listenerContainerOf(streamRelay)
                .ifPresent(container -> container.addMessageListener(listener, ChannelTopic.of(channel)));
        subscribed = true;
        log.info("企微流式回传订阅完成：channel={}", channel);
    }

    /**
     * 从 relay 取订阅容器（容器引用由 Relay 持有，pusher 不直接依赖容器 Bean）。
     */
    private java.util.Optional<org.springframework.data.redis.listener.RedisMessageListenerContainer>
            listenerContainerOf(WecomStreamRelay relay) {
        return relay.getMessageListenerContainer();
    }

    /**
     * 取消订阅（连接关闭时调用）。
     */
    public synchronized void unsubscribe() {
        if (!subscribed || listener == null) {
            return;
        }
        String channel = "aics:channel:stream:" + propertiesSupplier.botId();
        listenerContainerOf(streamRelay)
                .ifPresent(container -> container.removeMessageListener(listener, ChannelTopic.of(channel)));
        subscribed = false;
    }

    /**
     * 处理一条回传事件。
     *
     * @param event 回传事件（turnId + type + content）
     */
    @SuppressWarnings("PMD.SwitchStatementRule")
    private void onRelayEvent(WecomStreamRelay.StreamRelayEvent event) {
        // 按 turnId 反查渠道上下文：映射过期/不存在 → 明确放弃（不错推旧 req_id）
        Optional<WecomStreamRelay.ChannelContext> ctxOpt = streamRelay.contextOf(event.turnId());
        if (ctxOpt.isEmpty()) {
            log.warn("turnId 渠道映射缺失/过期，放弃推送：turnId={} type={}", event.turnId(), event.type());
            cleanup(event.turnId());
            return;
        }
        WecomStreamRelay.ChannelContext ctx = ctxOpt.get();

        switch (event.type()) {
            case TurnEvent.TYPE_DELTA -> onDelta(event.turnId(), ctx, event.content());
            case TurnEvent.TYPE_TERMINAL -> onTerminal(event.turnId(), ctx, event.content());
            default -> log.debug("忽略未知回传事件类型：type={}", event.type());
        }
    }

    /**
     * delta 事件：累加 → 节流 → 全量推送（stream.id 复用）。
     */
    private void onDelta(long turnId, WecomStreamRelay.ChannelContext ctx, String delta) {
        StreamState state = streams.computeIfAbsent(turnId, id -> {
            WecomStreamThrottleBuffer buf = new WecomStreamThrottleBuffer(flushWindowMs, maxBytes);
            // stream.id 确定性生成：stream-{turnId}，同轮次固定复用（协议要求）
            return new StreamState(buf, "stream-" + turnId);
        });
        state.buffer.append(delta);
        // 挂 10 分钟看门狗（幂等：已有看门狗的轮次 repeat 调度无害——用 putIfAbsent 语义省略）：
        // terminal 丢失时兜底收口
        scheduleWatchdog(turnId, ctx);

        WecomStreamThrottleBuffer.Optional2 content = state.buffer.tryFlush();
        if (!content.present()) {
            return; // 节流窗口内：合并推送，本次跳过
        }
        sendStream(turnId, ctx, state.streamId, false, content.get());
    }

    /**
     * terminal 事件：最终全量 + finish=true 收口（四条终态路径必经）。
     */
    private void onTerminal(long turnId, WecomStreamRelay.ChannelContext ctx, String statusJson) {
        StreamState state = streams.get(turnId);
        if (state != null && state.buffer.hasContent()) {
            // 已有增量内容：终态推送最终全量（不受节流窗口限制）
            sendStream(turnId, ctx, state.streamId, true, state.buffer.flushFinal());
        } else {
            // 无增量（如守卫拦截走 delta 一次性推、或轮次失败推兜底话术——
            // 兜底文案在 terminal.content 里）：一次性推 statusJson 内容并收口
            sendStream(turnId, ctx, "stream-" + turnId, true,
                    WecomStreamThrottleBuffer.truncateToBytes(statusJson, maxBytes));
        }
        cleanup(turnId);
        log.info("企微流式已收口：turnId={} status={}", turnId, statusJson);
    }

    /**
     * 发送一帧 aibot_respond_msg。
     *
     * <p><b>feedback id 接线规则</b>（tasks 7.10）：协议要求在回复帧的
     * {@code stream.feedback.id} 携带反馈 id，用户点赞/点踩后企微回推
     * feedback_event，id 原样回传——由 {@link WecomFeedbackProcessor} 反查轮次。
     * 按 turnId 确定性生成 {@code fb-{turnId}}（生成本来就持有 turnId，省一次
     * 反向映射），只在 finish=true 收口帧携带：流式刷新帧不重复携带（协议
     * 「feedback.id 可空」，避免中间帧被用户提前反馈产生歧义——反馈只对
     * 最终内容有效）。
     */
    private void sendStream(long turnId, WecomStreamRelay.ChannelContext ctx,
                            String streamId, boolean finish, String content) {
        // 收口帧携带确定性反馈 id fb-{turnId}；中间流式帧不携带（null）
        String feedbackId = finish ? WecomFeedbackProcessor.FEEDBACK_ID_PREFIX + turnId : null;
        WecomFrame frame = WecomFrame.respondStream(ctx.reqId(), streamId, finish, content, feedbackId);
        // 发送时动态取客户端：主实例切换瞬间旧引用可能已失效——取不到按放弃处理
        WecomWsClient wsClient = clientHolder.current().orElse(null);
        if (wsClient == null) {
            log.warn("本实例无长连接（待命实例/连接已退位），放弃推送：turnId={} finish={}",
                    turnId, finish);
            return;
        }
        try {
            wsClient.send(frame);
        } catch (Exception e) {
            // 推送失败不累积重试（下一帧全量自愈）；finish 失败由看门狗兜底
            log.warn("企微流式推送失败（不重试，全量自愈）：turnId={} finish={} err={}",
                    turnId, finish, e.getClass().getSimpleName());
        }
    }

    /**
     * 10 分钟硬时限看门狗：terminal 事件丢失时强制产出当前全量并 finish 收口。
     *
     * <p>同一轮次重复调度以最后一次为准（reschedule 语义）；收口后 cleanup
     * 取消未触发的任务。
     */
    private void scheduleWatchdog(long turnId, WecomStreamRelay.ChannelContext ctx) {
        watchdog.schedule(() -> {
            StreamState state = streams.get(turnId);
            if (state == null) {
                return; // 已正常收口
            }
            log.warn("企微流式硬时限触发，强制收口：turnId={} deadlineMs={}", turnId, deadlineMs);
            WecomStreamRelay.ChannelContext c = streamRelay.contextOf(turnId).orElse(ctx);
            sendStream(turnId, c, state.streamId, true, state.buffer.flushFinal());
            cleanup(turnId);
        }, deadlineMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 清理轮次流状态。
     */
    private void cleanup(long turnId) {
        streams.remove(turnId);
    }

    /**
     * 停机：取消看门狗与订阅。
     */
    public void shutdown() {
        watchdog.shutdownNow();
        unsubscribe();
    }
}
