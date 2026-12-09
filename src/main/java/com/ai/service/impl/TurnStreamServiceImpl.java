package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.RedisKeys;
import com.ai.common.TenantContext;
import com.ai.dto.TurnEvent;
import com.ai.dto.TurnView;
import com.ai.entity.Turn;
import com.ai.repository.TurnEventRepository;
import com.ai.repository.TurnRepository;
import com.ai.service.SseHeartbeat;
import com.ai.service.TurnStreamService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 轮次读路径实现：归属校验 + SSE 事件流订阅（tasks 2.6 / 2.7 / 2.8）。
 *
 * <p><b>分层边界</b>（CONSTITUTION §7.1）：HTTP 层只做协议转换，repository 只在
 * service 实现层出现。此前 SSE 订阅逻辑（含 turn / turn_event 直查）写在 Controller 里，
 * 属于分层违规，已整体下沉到本类——Controller 不得再依赖任何 repository。
 *
 * <p>流程：① 校验轮次归属 → ② 从 DB 读 after 之后已有事件补漏 →
 * ③ 订阅 Redis 频道收实时事件 → ④ seq 去重 → ⑤ 终态/超时清理订阅与 emitter。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnStreamServiceImpl implements TurnStreamService {

    private final TurnRepository turnRepository;
    private final TurnEventRepository turnEventRepository;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;
    /** SSE 心跳（tasks 2.6）：连接级保活帧，防中间代理掐断静默期连接。 */
    private final SseHeartbeat sseHeartbeat;

    /** SSE 超时：给足时间等长回答；前端终态后会主动 close。 */
    private static final long SSE_TIMEOUT_MS = 10 * 60 * 1000L;

    /**
     * 查询轮次终态（SSE 断线兜底）。跨租户一律 404，不泄漏资源存在性。
     *
     * <p>返回 {@link com.ai.dto.TurnView} 只读视图（tasks 0.12）：entity 不出 service 层，
     * 对外契约由 DTO 显式声明，实体字段演进不经评审不再自动泄漏到 HTTP 响应。
     */
    @Override
    public TurnView getTurn(long turnId) {
        return TurnView.from(requireOwnedTurn(turnId));
    }

    /**
     * SSE 订阅轮次事件：先补漏再实时，终态关闭。
     */
    @Override
    public SseEmitter subscribe(long turnId, long after) {
        requireOwnedTurn(turnId);

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        List<Long> sentSeq = new CopyOnWriteArrayList<>();
        long[] cursor = {after};

        // ① 补漏：先读 DB 中 after 之后已落库的事件（断线重连场景）
        try {
            List<com.ai.entity.TurnEvent> persisted = loadEvents(turnId, after);
            for (com.ai.entity.TurnEvent e : persisted) {
                push(emitter, new TurnEvent(e.getTurnId(), e.getSeq(), e.getType(), e.getPayload()));
                sentSeq.add(e.getSeq());
                cursor[0] = Math.max(cursor[0], e.getSeq());
            }
        } catch (Exception e) {
            log.warn("SSE 补漏读库失败（实时通道仍可用）：turnId={} err={}", turnId, e.getClass().getSimpleName());
        }

        // ② 实时订阅：Redis Pub/Sub，跨实例可达
        ChannelTopic topic = ChannelTopic.of(RedisKeys.turnEventChannel(turnId));
        // 用单元素数组持有 listener 引用，解决匿名内部类在自身定义中引用自身变量的编译问题
        MessageListener[] holder = new MessageListener[1];
        MessageListener listener = new MessageListener() {
            /**
             * Redis Pub/Sub 实时事件回调：反序列化后按 seq 去重推送，收到 terminal 事件即完成 SSE；
             * 单条消息异常只记日志不中断订阅，避免一个坏事件掐断整个流。
             */
            @Override
            public void onMessage(Message message, byte[] pattern) {
                try {
                    String json = new String(message.getBody(), StandardCharsets.UTF_8);
                    TurnEvent event = objectMapper.readValue(json, TurnEvent.class);
                    if (event.getSeq() <= cursor[0] || sentSeq.contains(event.getSeq())) {
                        return; // 去重：补漏已推过或重复投递
                    }
                    push(emitter, event);
                    sentSeq.add(event.getSeq());
                    cursor[0] = event.getSeq();
                    if (TurnEvent.TYPE_TERMINAL.equals(event.getType())) {
                        emitter.complete();
                        unsubscribe(topic, holder[0]);
                    }
                } catch (Exception e) {
                    log.warn("SSE 事件推送失败：turnId={} err={}", turnId, e.getClass().getSimpleName());
                }
            }
        };
        holder[0] = listener;
        listenerContainer.addMessageListener(listener, topic);

        // ③ 心跳（tasks 2.6）：连接建成即挂保活帧；订阅期模型思考/工具执行可能
        //    静默十几秒，无心跳会被中间代理掐断，前端拿不到 terminal。
        //    心跳不占业务 seq、不落库、不走 Pub/Sub（见 SseHeartbeat 类注释）。
        ScheduledFuture<?> heartbeatFuture = sseHeartbeat.start(emitter, turnId);
        // 收口点统一取消心跳：terminal 到达（onMessage 内）、正常完成、超时、异常四路均覆盖；
        // cancel 幂等，多处调用安全
        emitter.onCompletion(() -> {
            sseHeartbeat.cancel(heartbeatFuture);
            unsubscribe(topic, holder[0]);
        });
        emitter.onTimeout(() -> {
            sseHeartbeat.cancel(heartbeatFuture);
            unsubscribe(topic, holder[0]);
        });
        emitter.onError(e -> {
            sseHeartbeat.cancel(heartbeatFuture);
            unsubscribe(topic, holder[0]);
        });
        return emitter;
    }

    /** 归属校验：不存在或非本租户一律 404，避免泄漏资源存在性。 */
    private Turn requireOwnedTurn(long turnId) {
        TenantContext.Identity identity = TenantContext.current();
        Optional<Turn> opt = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery().eq(Turn::getId, turnId));
        if (opt.isEmpty() || !identity.getTenantId().equals(opt.get().getTenantId())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return opt.get();
    }

    /** 取消订阅：容器可能已停止，异常忽略即可。 */
    private void unsubscribe(ChannelTopic topic, MessageListener listener) {
        if (listener == null) {
            return;
        }
        try {
            listenerContainer.removeMessageListener(listener, topic);
        } catch (Exception ignored) {
            // SSE 关闭时容器可能已停止
        }
    }

    /** 从 turn_event 表读 after 之后的事件（补漏），按 seq 升序。 */
    private List<com.ai.entity.TurnEvent> loadEvents(long turnId, long after) {
        return turnEventRepository.list(Wrappers.<com.ai.entity.TurnEvent>lambdaQuery()
                .eq(com.ai.entity.TurnEvent::getTurnId, turnId)
                .gt(com.ai.entity.TurnEvent::getSeq, after)
                .orderByAsc(com.ai.entity.TurnEvent::getSeq));
    }

    /** 推送一条 SSE 事件：event 名统一用 type，data 为事件 JSON。 */
    private void push(SseEmitter emitter, TurnEvent event) {
        try {
            emitter.send(SseEmitter.event().name(event.getType()).data(event));
        } catch (Exception e) {
            log.debug("SSE send failed: {}", e.getClass().getSimpleName());
        }
    }
}
