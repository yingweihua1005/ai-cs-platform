package com.ai.channel.wecom;

import com.ai.service.TurnService;
import com.ai.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 企微轮次分发消费者（tasks 7.6）：任意实例消费 aics.turn.dispatch 执行轮次。
 *
 * <p><b>解耦语义</b>（wecom-channel spec「连接实例与执行实例解耦」）：持连接的
 * 主实例只负责收帧/解析/身份映射/分发；真正执行轮次的实例由 Kafka 分区决定，
 * 可以是任意实例。主实例故障时备实例接管连接继续分发；执行实例故障时
 * 消息留在 Kafka 由其他实例继续消费——两条链路互不拖累。
 *
 * <p><b>TenantContext 纪律</b>：TurnService.submit 只从 TenantContext 读身份
 * （设计上不信任消息体），消费路径必须显式 set 渠道租户身份后再调 submit，
 * finally clear 防止消费者线程复用串身份。
 *
 * <p><b>幂等与重试</b>：TurnService.submit 自带幂等键机制（重复消息返回同一
 * turnId），因此 Kafka 的 at-least-once 投递不会产生重复轮次。提交失败（限流/
 * 容量满/临时故障）抛异常让 Kafka 重投——_consumer 偏移在处理成功后才提交。
 *
 * <p><b>调用即等待</b>：submit 是异步模型（落 PENDING 轮次后立即返回 turnId），
 * 消费耗时只有「映射+落库」毫秒级——吞吐足够，无需自建线程池。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class WecomTurnDispatchConsumer {

    /** 渠道轮次提交用的幂等键前缀：msgid 即天然幂等键（渠道侧重复投递已去重，这里兜底重试语义）。 */
    private static final String IDEMPOTENCY_PREFIX = "wecom-msg-";

    private final TurnService turnService;
    private final ObjectMapper objectMapper;
    private final WecomPropertiesSupplier propertiesSupplier;
    private final WecomStreamRelay streamRelay;

    /**
     * 构造器：注入轮次服务与流式回传。
     */
    public WecomTurnDispatchConsumer(TurnService turnService,
                                     ObjectMapper objectMapper,
                                     WecomPropertiesSupplier propertiesSupplier,
                                     WecomStreamRelay streamRelay) {
        this.turnService = turnService;
        this.objectMapper = objectMapper;
        this.propertiesSupplier = propertiesSupplier;
        this.streamRelay = streamRelay;
    }

    /**
     * 消费分发事件：恢复身份 → 写 req_id/turnId 映射占位（7.7）→ 提交轮次。
     *
     * <p>Kafka 重试语义：本方法抛异常 = 本条处理失败，偏移不提交，broker 重投
     * （at-least-once）。submit 幂等保证重投不产生第二轮。
     *
     * @param record Kafka 消息（value 为 WecomTurnDispatchEvent JSON）
     */
    @KafkaListener(
            topics = "aics.turn.dispatch",
            groupId = "aics-channel",
            // Spring Boot 3.x 自动配置注册的监听容器工厂名是 kafkaListenerContainerFactory
            // （2.x 时代的 defaultKafkaListenerContainerFactory 已不存在，点名会 NoSuchBeanDefinition）
            containerFactory = "kafkaListenerContainerFactory")
    public void onDispatch(ConsumerRecord<String, String> record) {
        WecomTurnDispatchEvent event;
        try {
            event = objectMapper.readValue(record.value(), WecomTurnDispatchEvent.class);
        } catch (Exception e) {
            // 毒消息（无法反序列化）：记日志跳过——重投也不会成功，不能让它堵住分区
            log.error("分发事件反序列化失败，跳过毒消息：offset={} err={}",
                    record.offset(), e.getClass().getSimpleName());
            return;
        }

        // 设置渠道租户身份：submit 只从 TenantContext 读身份（不信任消息体字段）
        TenantContext.set(propertiesSupplier.tenantId(), event.userId());
        try {
            // 7.7 前置：提交前先把「渠道上下文」写入共享存储（req_id ↔ 会话），
            // 让流式回传与兜底收口在任何实例上都能关联到这条企微消息
            streamRelay.bindChannelContext(event);

            // 提交轮次：内部走 限流→幂等→会话→租约→落库→异步执行 全链路（不绕过任何安全检查）
            com.ai.dto.TurnSubmitRequest request = new com.ai.dto.TurnSubmitRequest();
            request.setSessionId(event.sessionId());
            request.setMessage(event.message());
            request.setIdempotencyKey(IDEMPOTENCY_PREFIX + event.msgId());
            com.ai.dto.TurnSubmitResponse response = turnService.submit(request);

            log.info("企微轮次已提交：turnId={} sessionId={} msgId={} offset={}",
                    response.getTurnId(), event.sessionId(), event.msgId(), record.offset());
            // 7.7 主映射：turnId → req_id/stream 上下文（TTL 覆盖 24h 回复窗口）
            streamRelay.bindTurn(response.getTurnId(), event);
        } catch (Exception e) {
            // 提交失败（限流/容量/临时故障）：抛出让 Kafka 重投；submit 幂等防重复执行
            log.warn("企微轮次提交失败待重投：msgId={} offset={} err={}",
                    event.msgId(), record.offset(), e.getClass().getSimpleName());
            throw new WecomDispatchRetryException(e);
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 分发重试异常标记：包装原始异常让 Kafka 错误处理器按可重试语义处理，
     * 同时避免异常类型泄漏到消费框架日志之外的层。
     */
    static class WecomDispatchRetryException extends RuntimeException {
        WecomDispatchRetryException(Throwable cause) {
            super(cause);
        }
    }
}
