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
import java.util.List;
import java.util.Optional;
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
 * <p>流程：① 校验轮次归属 → ② 先订阅 Redis 频道缓冲实时事件 →
 * ③ 从 DB 读 after 之后已有事件补漏 → ④ seq 去重 → ⑤ 终态/超时清理订阅与 emitter。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnStreamServiceImpl implements TurnStreamService {
    /** 成功完成且具有正式答复的轮次。 */
    private static final String SUCCEEDED = "SUCCEEDED";
    private static final String BOUND = "BOUND";
    /** 用户反馈的最高星级。 */
    private static final int MAX_RATING = 5;
    private static final int MAX_WINDOW = 512;

    private final TurnRepository turnRepository;
    private final TurnEventRepository turnEventRepository;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;
    /** SSE 心跳（tasks 2.6）：连接级保活帧，防中间代理掐断静默期连接。 */
    private final SseHeartbeat sseHeartbeat;
    private final com.ai.service.EvaluationService evaluation;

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
        Turn turn = requireOwnedTurn(turnId);
        Runnable check = evaluation.subscriptionCheck(turn);
        if (BOUND.equals(turn.getDeliveryMode())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        ChannelTopic topic = ChannelTopic.of(RedisKeys.turnEventChannel(turnId));
        /** 注册期间到达的事件先缓冲，数据库补读结束再切换实时。每个订阅独占有界窗口。 */
        class Subscription implements MessageListener {
            private final java.util.TreeMap<Long, TurnEvent> pending = new java.util.TreeMap<>();
            private long cursor = after;
            private boolean live;
            private boolean done;

            @Override
            public synchronized void onMessage(Message message, byte[] pattern) {
                try {
                    accept(objectMapper.readValue(message.getBody(), TurnEvent.class));
                } catch (Exception error) {
                    done = true;
                    emitter.completeWithError(error);
                }
            }

            private synchronized void accept(TurnEvent event) {
                if (done || event.getTurnId() != turnId || event.getSeq() <= cursor) {
                    return;
                }
                pending.put(event.getSeq(), event);
                if (pending.size() > MAX_WINDOW) {
                    done = true;
                    emitter.completeWithError(new IllegalStateException("续读窗口已满，请重连"));
                    return;
                }
                if (live) {
                    drain(false);
                }
            }

            private synchronized void drain(boolean replay) {
                live = true;
                while (!done && !pending.isEmpty()) {
                    // 补读结果已按序排列，实时线程乱序只消费连续前缀。
                    if (!replay && pending.firstKey() != cursor + 1) {
                        return;
                    }
                    TurnEvent event = pending.pollFirstEntry().getValue();
                    if (check != null) {
                        check.run();
                    }
                    push(emitter, event);
                    cursor = event.getSeq();
                    if (TurnEvent.TYPE_TERMINAL.equals(event.getType())) {
                        done = true;
                        emitter.complete();
                    }
                }
            }
        }
        Subscription subscription = new Subscription();
        listenerContainer.addMessageListener(subscription, topic);
        ScheduledFuture<?> heartbeat = sseHeartbeat.start(emitter, turnId, check);
        Runnable close = () -> {
            sseHeartbeat.cancel(heartbeat);
            unsubscribe(topic, subscription);
        };
        emitter.onCompletion(close);
        emitter.onTimeout(close);
        emitter.onError(error -> close.run());
        try {
            for (var event : loadEvents(turnId, after)) {
                subscription.accept(new TurnEvent(turnId, event.getSeq(), event.getType(), event.getPayload()));
            }
            subscription.drain(true);
        } catch (RuntimeException failure) {
            close.run();
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return emitter;
    }

    /** 同租户也必须复核用户归属，禁止通过事件接口绕过诊断授权。 */
    private Turn requireOwnedTurn(long turnId) {
        TenantContext.Identity identity = TenantContext.current();
        Optional<Turn> opt = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery().eq(Turn::getId, turnId));
        if (opt.isEmpty() || !identity.getTenantId().equals(opt.get().getTenantId())
                || !identity.getUserId().equals(opt.get().getUserId())) {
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
            throw new IllegalStateException("SSE 客户端断开", e);
        }
    }

    /**
     * 按修订号保存本人对成功回答的评价，重复内容保持幂等。
     * @param id 来源轮次
     * @param stars 用户主动选择的一至五星
     * @param solved 是否解决
     * @param version 修改前的版本
     * @return 保存后的轮次和最新反馈
     * @throws com.ai.common.BizException 轮次不可用、输入错误或并发修改
     */
    @Override
    public TurnView feedback(long id, int stars, boolean solved, long version) {
        Turn t = requireOwnedTurn(id);
        if (!SUCCEEDED.equals(t.getStatus()) || stars < 1 || stars > MAX_RATING || version < 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
        if (Integer.valueOf(stars).equals(t.getFeedbackRating()) && Boolean.valueOf(solved).equals(t.getFeedbackResolved())) {
            return TurnView.from(t);
        }
        if (!turnRepository.feedback(id, t.getUserId(), stars, solved, version)) {
            throw new BizException(ErrorCode.FEEDBACK_CHANGED);
        }
        return getTurn(id);
    }

}
