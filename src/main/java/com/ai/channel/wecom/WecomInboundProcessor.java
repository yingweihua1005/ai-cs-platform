package com.ai.channel.wecom;

import com.ai.channel.ChannelConnectionLease;
import com.ai.common.TenantContext;
import com.ai.entity.ChannelMsgDedup;
import com.ai.repository.ChannelMsgDedupRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDateTime;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * 企微入站处理器：把协议帧翻译为业务动作（tasks 7.3~7.6 编排）。
 *
 * <p>处理流水线（详见 {@link WecomInboundHandler} 接口注释）：
 * 帧分发 → 解析 → msgid 去重 → 非文本应答 / 文本入列分发。
 * 每一步的失败都被限制在「这一条消息」内——绝不抛异常打断长连接。
 *
 * <p><b>msgid 去重的真实语义</b>（tasks 7.3 判据）：企微服务端对同一用户消息
 * 可能重复投递（至少一次投递语义），channel_msg_dedup 表
 * uk(tenant_id, channel, msg_id) 是权威判据——插入成功表示首次收到，
 * uk 冲突表示重复投递，直接丢弃不产生第二轮。hitTurnId 在提交轮次后由
 * 调用方回填（本类先占位 0，7.6 消费侧提交后 UPDATE）——为什么占位可行：
 * uk 只含 (tenant, channel, msg_id)，turn_id 不参与唯一性判断。
 *
 * <p><b>TenantContext 纪律</b>：渠道消息不走 AuthFilter，本处理器是身份注入点——
 * resolveOrCreate 与去重落库都依赖租户拦截器，必须在 set 身份后执行，
 * finally clear 防止回调线程复用串租户。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class WecomInboundProcessor implements WecomInboundHandler {

    /** 事件回调命令名：按 eventtype 分发，feedback_event 走反馈处理器（tasks 7.10）。 */
    private static final String CMD_EVENT_CALLBACK = "aibot_event_callback";

    /** 企微事件回调类型：反馈事件（点赞/点踩，tasks 7.10）。 */
    private static final String EVENT_TYPE_FEEDBACK = "feedback_event";

    private final WecomInboundParser parser;
    private final WecomIdentityService identityService;
    private final ChannelMsgDedupRepository dedupRepository;
    private final WecomUnsupportedReplier unsupportedReplier;
    private final WecomTurnDispatcher dispatcher;
    private final WecomPropertiesSupplier propertiesSupplier;
    private final WecomFeedbackProcessor feedbackProcessor;

    /**
     * 构造器：注入渠道各组件。
     *
     * <p>连接层事实：租约选主在连接层已完成（只有主实例会建连收帧），本处理器
     * 无需感知租约——帧由连接层（后续 WecomConnectionManager）转发进来。
     */
    public WecomInboundProcessor(WecomInboundParser parser,
                                 WecomIdentityService identityService,
                                 ChannelMsgDedupRepository dedupRepository,
                                 WecomUnsupportedReplier unsupportedReplier,
                                 WecomTurnDispatcher dispatcher,
                                 WecomPropertiesSupplier propertiesSupplier,
                                 WecomFeedbackProcessor feedbackProcessor) {
        this.parser = parser;
        this.identityService = identityService;
        this.dedupRepository = dedupRepository;
        this.unsupportedReplier = unsupportedReplier;
        this.dispatcher = dispatcher;
        this.propertiesSupplier = propertiesSupplier;
        this.feedbackProcessor = feedbackProcessor;
    }

    /**
     * 处理一帧：按 cmd 分发，任何异常都限制在本帧内。
     */
    @Override
    @SuppressWarnings("PMD.SwitchStatementRule")
    public void handle(JsonNode frame) {
        Optional<String> cmdOpt = WecomInboundHandler.cmdOf(frame);
        if (cmdOpt.isEmpty()) {
            log.warn("企微入站帧缺 cmd，丢弃：{}", safeSummary(frame));
            return;
        }
        String cmd = cmdOpt.get();
        switch (cmd) {
            case "aibot_msg_callback" -> handleMsgCallback(frame);
            // 事件回调统一入口：aibot_event_callback 内按 eventtype 细分（当前仅反馈，
            // 后续事件类型如转接人工在此扩展），未识别的事件类型 debug 忽略
            case CMD_EVENT_CALLBACK -> handleEventCallback(frame);
            default -> log.debug("忽略未知命令帧：cmd={}", cmd);
        }
    }

    /**
     * 处理事件回调帧：按 body.event.eventtype 细分分发。
     *
     * <p>协议结构：{@code aibot_event_callback} 的 body.event.eventtype 标识事件
     * 种类，feedback_event 对应点赞/点踩反馈（tasks 7.10）。其他事件类型当前
     * 不处理——记 debug 日志忽略（不抛异常，连接不受影响）。
     */
    private void handleEventCallback(JsonNode frame) {
        String eventType = frame.path("body").path("event").path("eventtype").asText("");
        if (EVENT_TYPE_FEEDBACK.equals(eventType)) {
            // 反馈事件同样需要租户身份（去重与落库的租户拦截器从 TenantContext 读），
            // 身份注入模式与 handleMsgCallback 一致：finally clear 防回调线程串租户
            TenantContext.set(propertiesSupplier.tenantId(), "wecom-channel");
            try {
                feedbackProcessor.handle(frame);
            } finally {
                TenantContext.clear();
            }
        } else {
            log.debug("忽略未支持的事件类型：eventtype={}", eventType);
        }
    }

    /**
     * 处理消息回调帧：解析 → 去重 → 分支（非文本应答 / 文本分发）。
     */
    private void handleMsgCallback(JsonNode frame) {
        WecomInboundMessage msg = parser.parse(frame);
        if (msg == null) {
            // 坏帧（缺关键定位字段）：记日志丢帧，连接与后续消息不受影响
            log.warn("企微回调帧解析失败，丢弃：{}", safeSummary(frame));
            return;
        }

        // 设置渠道租户身份：身份映射与去重落库的租户拦截器都从这里读 tenantId
        TenantContext.set(propertiesSupplier.tenantId(), "wecom-channel");
        try {
            // 1) msgid 去重：插入成功 = 首次收到；uk 冲突 = 重复投递，丢弃
            boolean firstSeen = recordMsgId(msg);
            if (!firstSeen) {
                log.info("重复 msgid，丢弃不产生第二轮：msgid={} reqId={}", msg.getMsgId(), msg.getReqId());
                return;
            }

            // 2) 非文本消息（image/file/video/mixed）：按 req_id 回「暂不支持」，不进轮次
            if (msg.getText() == null) {
                unsupportedReplier.replyUnsupported(msg);
                return;
            }

            // 3) 文本/voice：身份映射（首访建号/续接会话）→ Kafka 分发到任意实例执行
            WecomIdentityService.ResolvedIdentity identity = identityService.resolveOrCreate(
                    msg.getFromUserId(), msg.getChatId(), msg.getChatType());
            dispatcher.dispatch(msg, identity);
            log.info("企微入站已分发：msgid={} chatType={} userId={} sessionId={}",
                    msg.getMsgId(), msg.getChatType(), identity.userId(), identity.sessionId());
        } catch (Exception e) {
            // 单条消息处理失败（映射/分发/去重的意外异常）：记日志，不影响连接与下一条
            log.error("企微入站处理失败：msgid={} reqId={} err={}",
                    msg.getMsgId(), msg.getReqId(), e.getClass().getSimpleName(), e);
        } finally {
            // 回调线程由 WsClient 复用：必须清理身份防串租户
            TenantContext.clear();
        }
    }

    /**
     * 记录 msgid 去重行。
     *
     * @param msg 入站消息
     * @return true = 首次收到（继续处理）；false = 重复投递（丢弃）
     */
    private boolean recordMsgId(WecomInboundMessage msg) {
        ChannelMsgDedup dedup = new ChannelMsgDedup();
        dedup.setChannel(WecomIdentityService.CHANNEL_WECOM);
        dedup.setMsgId(msg.getMsgId());
        // turnId 占位 0：轮次在消费实例提交后由 7.7 映射回填（uk 不含 turn_id，占位不影响唯一性）
        dedup.setTurnId(0L);
        dedup.setCreatedAt(LocalDateTime.now());
        dedup.setUpdatedAt(LocalDateTime.now());
        try {
            dedupRepository.save(dedup);
            return true;
        } catch (DataIntegrityViolationException e) {
            // uk(tenant, channel, msg_id) 冲突 = 重复投递（判据「重复 msgid 不产生第二轮」）
            return false;
        }
    }

    /**
     * 帧安全摘要（日志用）：只输出 cmd 与 req_id，不打印完整帧（防敏感内容入日志）。
     */
    private String safeSummary(JsonNode frame) {
        JsonNode headers = frame.get("headers");
        String reqId = headers == null ? "?" : String.valueOf(headers.get("req_id"));
        return "cmd=" + frame.path("cmd").asText("?") + " reqId=" + reqId;
    }
}
