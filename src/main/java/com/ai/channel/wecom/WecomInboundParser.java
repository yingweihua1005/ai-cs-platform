package com.ai.channel.wecom;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 企微入站消息解析器（tasks 7.3）。
 *
 * <p>把 {@code aibot_msg_callback} 帧解析为 {@link WecomInboundMessage}。
 * 解析是纯函数：不碰数据库、不碰 Redis、无状态——协议字段的容错与归一化
 * 全部收在这一层，下游拿到的就是干净的结构化数据。
 *
 * <p><b>协议事实依据</b>（research-wecom-protocol.md §3）：
 * <pre>
 * { "cmd": "aibot_msg_callback", "headers": { "req_id": "..." },
 *   "body": { "msgid": "...", "aibotid": "...", "chatid": "..."（仅群聊）,
 *             "chattype": "group"|"single", "from": { "userid": "..." },
 *             "msgtype": "text", "text": { "content": "@RobotA hello" } } }
 * </pre>
 *
 * <p><b>群聊 @前缀去除的容错</b>：官方样例是 {@code @RobotA hello robot}——
 * @符号后跟机器人名。但实际出现的形态可能包括全角＠、@后直接跟空格（机器人名
 * 含空格或未携带）、多个空格等。解析规则：跳过 @ 或 ＠ 开头的第一个连续非空白段
 * （即机器人名），再吞掉其后紧邻的空白，余下部分才是正文。若去完前缀正文为空，
 * 保留空串由上层决定是否应答（避免群聊里纯 @ 问候产生空轮次）。
 *
 * <p><b>voice 特例</b>（tasks 7.5 边界内的顺路事实）：voice.content 是服务端
 * 已转写的文本，本解析器把它当作正文提取（msgType 仍为 voice，上层可据此区分
 * 应答文案），而不是按「暂不支持」处理。
 *
 * @author ai-cs-platform
 */
@org.springframework.stereotype.Component
public class WecomInboundParser {

    /** 企微消息类型：文本（text.content 为正文）。 */
    private static final String MSG_TYPE_TEXT = "text";

    /** 企微消息类型：语音（voice.content 为服务端转写文本）。 */
    private static final String MSG_TYPE_VOICE = "voice";

    /** @ 提及前缀：半角 @。 */
    private static final char MENTION_AT = '@';

    /** @ 提及前缀：全角 ＠。 */
    private static final char MENTION_AT_FULLWIDTH = '＠';

    /**
     * 解析回调帧为类型化入站消息。
     *
     * <p><b>不抛解析异常</b>：协议帧缺失关键字段时返回 null，由调用方丢弃该帧并记日志。
     * 理由：渠道入口是长连接常驻路径，单帧解析失败绝不能中断连接（wecom-channel spec
     * 「非文本消息不中断渠道」场景的同源要求——坏帧丢帧，坏类型答暂不支持）。
     *
     * <p>字段缺失容忍矩阵：
     * <ul>
     *   <li>body / msgid / chattype / from.userid / req_id 任一缺失 → null（无法定位会话或去重）；</li>
     *   <li>chatid 缺失 → 单聊语义，置空串（协议规定仅群聊返回）；</li>
     *   <li>text 缺失（非文本消息）→ text 为 null，msgType 照常透出；</li>
     *   <li>群聊 text 缺 @前缀（用户直接回复）→ 不强行去前缀，原文返回（容错优于报错）。</li>
     * </ul>
     *
     * @param frame 完整回调帧 JSON（parse 后的树）
     * @return 解析结果；无法解析返回 null
     */
    public WecomInboundMessage parse(JsonNode frame) {
        JsonNode body = frame.get("body");
        if (body == null) {
            return null;
        }
        String msgId = textOrNull(body.get("msgid"));
        String chatType = textOrNull(body.get("chattype"));
        JsonNode from = body.get("from");
        String fromUserId = from == null ? null : textOrNull(from.get("userid"));
        String reqId = WecomInboundMessage.extractReqId(frame);
        // msgid / chattype / userid / req_id 四个是下游工作的前提：去重、会话定位、身份映射、回复关联
        if (msgId == null || chatType == null || fromUserId == null || reqId == null) {
            return null;
        }
        // chatid 仅群聊返回；缺失或空都归一为空串，与 channel_identity.external_chat_id 的
        // DEFAULT '' 约定一致（单聊行 external_chat_id='' 依然满足 uk 唯一性）
        String chatId = textOrNull(body.get("chatid"));
        if (chatId == null) {
            chatId = "";
        }
        String msgType = textOrNull(body.get("msgtype"));
        if (msgType == null) {
            msgType = "";
        }
        String text = extractText(body, msgType, chatType);
        return new WecomInboundMessage(msgId, msgType, fromUserId, chatId, chatType, text, reqId);
    }

    /**
     * 提取提问正文：text 消息取 text.content，voice 消息取转写文本，其余消息类型返回 null。
     *
     * <p>群聊的 text.content 带 @机器人 前缀，单聊不带——前缀去除只在群聊路径执行，
     * 单聊保留原文（用户在单聊里手打 @xxx 属于正文的一部分，去除了反而篡改提问）。
     *
     * @param body     回调帧 body
     * @param msgType  消息类型
     * @param chatType 会话类型
     * @return 正文；非文本消息返回 null
     */
    private String extractText(JsonNode body, String msgType, String chatType) {
        boolean group = WecomInboundMessage.CHAT_TYPE_GROUP.equals(chatType);
        if (MSG_TYPE_TEXT.equals(msgType)) {
            String content = textOrNull(body.path("text").get("content"));
            if (content == null) {
                return null;
            }
            return group ? stripMentionPrefix(content) : content.trim();
        }
        if (MSG_TYPE_VOICE.equals(msgType)) {
            // voice 特例：content 是服务端语音转写文本，直接可用；单聊场景为主，群聊同样可能带 @前缀
            String content = textOrNull(body.path("voice").get("content"));
            if (content == null) {
                return null;
            }
            return group ? stripMentionPrefix(content) : content.trim();
        }
        // image / file / video / mixed：7.5 由上层按 req_id 回「暂不支持」，解析层不产正文
        return null;
    }

    /**
     * 去除群聊消息开头的 {@code @机器人名} 前缀。
     *
     * <p>规则（对全角/半角 @ 都生效）：若首段以 @ 或 ＠ 开头，跳过 @ 与其后的第一个
     * 连续非空白段（机器人名），再吞掉紧随的空白。@后直接是空白（机器人名缺失或
     * 携带在后续段）时只吞 @ 与空白。若整条消息只有一个 @段（即正文为空），返回空串。
     *
     * <p>用循环而非正则：协议里机器人名可能含任意字符（含正则元字符），逐字符判断
     * 比构造白名单正则更直白且无回溯风险。
     *
     * @param content 群聊原文（如 "@RobotA hello robot"）
     * @return 去前缀后的正文（如 "hello robot"）
     */
    private String stripMentionPrefix(String content) {
        String s = content.trim();
        if (s.isEmpty()) {
            return "";
        }
        // 只处理首段：@ 在消息中间（如"你好@机器人"）是正文语义，不是提及前缀
        char first = s.charAt(0);
        if (first != MENTION_AT && first != MENTION_AT_FULLWIDTH) {
            return s;
        }
        int i = 1;
        // 跳过机器人名：@ 后的第一个连续非空白段
        while (i < s.length() && !Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        // 吞掉紧随的空白（可能多个）：@名 与正文之间的分隔
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return s.substring(i).trim();
    }

    /**
     * JSON 文本节点安全取值：null 或缺失节点返回 null，否则返回文本。
     *
     * <p>asText() 对 NullNode 返回 "null" 字符串的坑在这里拦截：显式判断 isNull。
     *
     * @param node JSON 节点
     * @return 文本值；节点缺失或为 null 节点返回 null
     */
    private String textOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String s = node.asText();
        return s.isEmpty() ? null : s;
    }
}
