package com.ai.channel.wecom;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 企微入站消息解析结果（tasks 7.3）。
 *
 * <p>把 {@code aibot_msg_callback} 帧的 body 解析为类型化的入站消息，供下游
 * （身份映射、去重、轮次提交）消费。解析与业务分离：本类只承载数据，
 * 解析逻辑在 {@link WecomInboundParser}。
 *
 * <p><b>群聊与单聊的关键差异</b>：
 * <ul>
 *   <li>群聊：{@code chatid} 有值、{@code text.content} 带 {@code @机器人} 前缀（需去除）；</li>
 *   <li>单聊：{@code chatid} 缺失（空串），文本就是用户原文。</li>
 * </ul>
 *
 * @author ai-cs-platform
 */
public class WecomInboundMessage {

    /** 回调帧头部的请求 ID 键（企微协议字段名）。 */
    private static final String HEADER_REQ_ID = "req_id";

    /** 会话类型：单聊。与协议帧 {@code chattype} 取值一致。 */
    public static final String CHAT_TYPE_SINGLE = "single";

    /** 会话类型：群聊。与协议帧 {@code chattype} 取值一致。 */
    public static final String CHAT_TYPE_GROUP = "group";

    /** 消息去重键（协议帧 body.msgid，服务端可能重复投递）。 */
    private final String msgId;

    /** 消息类型（text / image / voice / file / video / mixed）。 */
    private final String msgType;

    /** 发送者企微 userid（群聊与单聊都有）。 */
    private final String fromUserId;

    /** 群聊 chatid；单聊为空串（协议规定 chatid 仅群聊返回）。 */
    private final String chatId;

    /** 会话类型（single / group）。 */
    private final String chatType;

    /**
     * 提问正文：单聊为 text.content 原文；群聊为去除 {@code @机器人} 前缀后的正文。
     *
     * <p>非文本消息（7.5）此字段为 null——解析层不做「暂不支持」的应答决策，
     * 只把 msgType 透出由上层决定。
     */
    private final String text;

    /** 原始回调帧 headers.req_id（回复必须透传同一个值）。 */
    private final String reqId;

    /**
     * 构造器：由解析器调用，字段语义见各字段注释。
     */
    public WecomInboundMessage(String msgId, String msgType, String fromUserId,
                               String chatId, String chatType, String text, String reqId) {
        this.msgId = msgId;
        this.msgType = msgType;
        this.fromUserId = fromUserId;
        this.chatId = chatId;
        this.chatType = chatType;
        this.text = text;
        this.reqId = reqId;
    }

    /**
     * 从回调帧 body 提取 msgid（去重键，可能重复投递）。
     */
    public String getMsgId() {
        return msgId;
    }

    /**
     * 消息类型（text / image / voice / file / video / mixed）。
     */
    public String getMsgType() {
        return msgType;
    }

    /**
     * 发送者企微 userid。
     */
    public String getFromUserId() {
        return fromUserId;
    }

    /**
     * 群聊 chatid；单聊为空串。
     */
    public String getChatId() {
        return chatId;
    }

    /**
     * 会话类型（single / group）。
     */
    public String getChatType() {
        return chatType;
    }

    /**
     * 提问正文（群聊已去 @前缀）；非文本消息为 null。
     */
    public String getText() {
        return text;
    }

    /**
     * 原始回调帧 headers.req_id（回复透传）。
     */
    public String getReqId() {
        return reqId;
    }

    /**
     * 是否群聊。
     *
     * <p>以 chatType 字符串判断而非 chatId 非空：协议演进中 chatid 的存在性
     * 不是群聊的稳定判据，chattype 才是显式声明。
     */
    public boolean isGroup() {
        return CHAT_TYPE_GROUP.equals(chatType);
    }

    /**
     * 从原始帧 JSON 提取回复所需的最小信息（req_id），供 7.5「暂不支持」应答复用。
     *
     * <p>静态工具而非实例方法：非文本消息不走完整解析路径，但同样需要 req_id 回复。
     *
     * @param rawFrame 原始回调帧 JSON
     * @return headers.req_id；缺失返回 null（调用方按协议应丢弃无法关联的帧）
     */
    public static String extractReqId(JsonNode rawFrame) {
        JsonNode headers = rawFrame.get("headers");
        if (headers == null || headers.get(HEADER_REQ_ID) == null) {
            return null;
        }
        return headers.get(HEADER_REQ_ID).asText();
    }
}
