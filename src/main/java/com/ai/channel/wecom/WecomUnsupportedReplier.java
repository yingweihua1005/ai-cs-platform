package com.ai.channel.wecom;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 非文本消息「暂不支持」应答器（tasks 7.5）。
 *
 * <p>收到 image / file / video / mixed 等本阶段不处理的消息类型时，按该回调的
 * req_id 回复一条一次性流式说明（finish=true 直接收口），保证用户始终有反馈、
 * 不产生悬挂流（spec 判据：按 req_id 回一条说明；不抛异常、不产生悬挂流）。
 *
 * <p><b>为什么用 stream 而不是其他 msgtype</b>：长连接模式下渠道回复帧只支持
 * stream（流式全量文本）。一次性说明就是「一段全量文本 + finish=true」，
 * 无需 stream.id 复用与节流。
 *
 * <p><b>发送失败语义</b>：应答失败（连接已断/推送窗口超时）只记日志——
 * 渠道路径的目标是尽力告知，不能因为应答失败反过来打断连接处理。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WecomUnsupportedReplier {

    /** 暂不支持说明文案：对用户说明现状，不暴露内部术语。 */
    static final String UNSUPPORTED_TEXT =
            "暂时不支持处理这类消息，请直接发送文字提问。";

    /** 客户端持有器：连接主实例才持有客户端（待命实例上无连接可发）。 */
    private final WecomClientHolder clientHolder;
    /** 配置供给（取 BotID 作日志定位）。 */
    private final WecomPropertiesSupplier propertiesSupplier;

    /**
     * 按回调 req_id 回复「暂不支持」并立即收口。
     *
     * <p>stream.id 用一次性值（req_id 前缀 + 随机数）：说明文案一次发完即 finish，
     * 不存在后续刷新，无需复用规则约束下的固定 id。feedback 不携带（说明文案
     * 无需收集用户反馈）。
     *
     * @param msg 已解析的入站消息（取 reqId）
     */
    public void replyUnsupported(WecomInboundMessage msg) {
        // stream.id 一次性生成：one-shot:{reqId}:{短随机}——协议要求 id 唯一即可
        String streamId = "one-shot:" + msg.getReqId() + ":"
                + Long.toHexString(System.nanoTime());
        WecomFrame frame = WecomFrame.respondStream(msg.getReqId(), streamId,
                true, UNSUPPORTED_TEXT, null);
        // 待命实例无客户端（理论上消息只会从主实例进来，防御性兜底）：尽力告知直接放弃
        WecomWsClient wsClient = clientHolder.current().orElse(null);
        if (wsClient == null) {
            log.warn("本实例无长连接（待命实例），放弃暂不支持应答：reqId={}", msg.getReqId());
            return;
        }
        try {
            wsClient.send(frame);
            log.info("非文本消息已回复暂不支持：msgType={} reqId={}", msg.getMsgType(), msg.getReqId());
        } catch (Exception e) {
            // 尽力告知：发送失败不影响连接（连接层有自己的重连语义）
            log.warn("暂不支持应答发送失败（不影响连接）：reqId={} err={}",
                    msg.getReqId(), e.getClass().getSimpleName());
        }
    }
}
