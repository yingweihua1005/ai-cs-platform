package com.ai.channel.wecom;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * 企微轮次分发器（tasks 7.6）：连接实例把入站消息投递到 Kafka。
 *
 * <p>分区策略：按 chatId 分区键（单聊是空串则退化用 externalUserId）——
 * 同一会话的消息进同一分区保序（同一会话的流式回复顺序一致），不同会话
 * 分散到不同分区并行执行。
 *
 * <p><b>发送失败语义</b>：dispatch 抛异常会沿调用链向上传播到入站处理器——
 * 此时 msgid 已落去重表（首见），若分发失败这条消息不会再被处理（下一轮重复
 * 投递会被去重拦下）。为避免消息丢失，分发失败时删除去重行让重投递可以重新
 * 进入流水线（企微对未应答消息有重投递机制；即使不重投也只是丢一条用户消息，
 * 可接受——不能为了「绝不丢」而引入本地 outbox 复杂度，R1 明确边界）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class WecomTurnDispatcher {

    /** 分发主题（与 WecomTurnDispatchConsumer 的 @KafkaListener 对应）。 */
    public static final String TOPIC = "aics.turn.dispatch";

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final ChannelMsgDedupCompensator dedupCompensator;

    /**
     * 构造器：注入 Kafka 生产者与去重补偿。
     */
    public WecomTurnDispatcher(KafkaTemplate<String, String> kafkaTemplate,
                               ObjectMapper objectMapper,
                               ChannelMsgDedupCompensator dedupCompensator) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.dedupCompensator = dedupCompensator;
    }

    /**
     * 分发一条入站消息到执行集群。
     *
     * @param msg      入站消息
     * @param identity 身份映射结果
     */
    public void dispatch(WecomInboundMessage msg, WecomIdentityService.ResolvedIdentity identity) {
        WecomTurnDispatchEvent event = new WecomTurnDispatchEvent(
                msg.getMsgId(), msg.getReqId(), msg.getChatId(), msg.getChatType(),
                identity.userId(), identity.sessionId(), msg.getText());
        try {
            String json = objectMapper.writeValueAsString(event);
            // 分区键 = chatId（群）或 userId（单聊）：同一会话保序
            String partitionKey = msg.getChatId().isEmpty() ? identity.userId() : msg.getChatId();
            kafkaTemplate.send(TOPIC, partitionKey, json);
        } catch (Exception e) {
            // 分发失败：回滚去重行（删除），让企微重投递或用户重发能重新进入流水线
            log.error("分发失败，回滚去重行：msgid={} err={}", msg.getMsgId(), e.getClass().getSimpleName(), e);
            dedupCompensator.remove(msg.getMsgId());
            throw new IllegalStateException("企微消息分发失败：msgid=" + msg.getMsgId(), e);
        }
    }

    /**
     * 去重行补偿删除器（独立组件：事务边界与 dispatcher 解耦）。
     */
    @org.springframework.stereotype.Component
    public static class ChannelMsgDedupCompensator {
        private final com.ai.repository.ChannelMsgDedupRepository dedupRepository;

        ChannelMsgDedupCompensator(com.ai.repository.ChannelMsgDedupRepository dedupRepository) {
            this.dedupRepository = dedupRepository;
        }

        /**
         * 按 msgid 删除去重行（分发失败的回滚补偿）。
         *
         * @param msgId 渠道消息 ID
         */
        void remove(String msgId) {
            try {
                dedupRepository.remove(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.ai.entity.ChannelMsgDedup>()
                        .eq(com.ai.entity.ChannelMsgDedup::getMsgId, msgId));
            } catch (Exception e) {
                // 补偿失败只记日志：最坏情况是该消息无法重处理（用户重发即可恢复）
                org.slf4j.LoggerFactory.getLogger(ChannelMsgDedupCompensator.class)
                        .warn("去重行补偿删除失败：msgId={} err={}", msgId, e.getClass().getSimpleName());
            }
        }
    }
}
