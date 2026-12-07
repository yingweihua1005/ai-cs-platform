package com.ai.channel.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 企微长连接协议帧：统一封装「cmd + headers.req_id + body」三段结构。
 *
 * <p>协议事实（research-wecom-protocol.md）：长连接上所有命令与回调都是同一帧格式——
 * {@code cmd} 标识命令类型（aibot_subscribe / ping / aibot_respond_msg / aibot_msg_callback /
 * aibot_event_callback），{@code headers.req_id} 关联请求与响应（订阅/心跳是自生成，
 * 回复消息必须透传回调帧的 req_id），{@code body} 承载业务字段。
 *
 * <p>为什么封装成帧对象而不是各处直接拼 Map：协议字段名散落拼装极易出现
 * 「req_id 忘透传」「stream.id 复用错」这类静默错误；集中到一个工厂类后，
 * 发送侧帧构造只有这几处，字段正确性有单测兜底。
 *
 * <p>原始 JSON 用 Jackson ObjectNode 承载而非强类型 POJO：回调帧的 body 结构随
 * msgtype 变化（text/image/event...），强类型建模会漏字段；接收侧统一走 JsonNode
 * 按需取值，保持对协议演进的容错。
 *
 * @author ai-cs-platform
 */
public final class WecomFrame {

    /** 帧的完整 JSON（含 cmd/headers/body 三段）。 */
    private final ObjectNode root;

    private WecomFrame(ObjectNode root) {
        this.root = root;
    }

    /**
     * 从服务端下发的原始 JSON 文本解析为帧。
     *
     * @param json 服务端下发的帧文本
     * @return 帧对象；解析失败抛 IllegalArgumentException（由上层按连接错误处理）
     */
    public static WecomFrame parse(String json) {
        try {
            JsonNode node = Mappers.readTree(json);
            if (!(node instanceof ObjectNode obj)) {
                throw new IllegalArgumentException("帧不是 JSON 对象: " + json);
            }
            return new WecomFrame(obj);
        } catch (Exception e) {
            throw new IllegalArgumentException("帧解析失败: " + e.getMessage(), e);
        }
    }

    /**
     * 构造订阅帧（开发者 → 企微，握手后第一个命令）。
     *
     * @param reqId  开发者生成的唯一请求 id
     * @param botId  机器人 BotID
     * @param secret 长连接专用 Secret
     * @return 订阅帧
     */
    public static WecomFrame subscribe(String reqId, String botId, String secret) {
        ObjectNode root = Mappers.createObjectNode();
        root.put("cmd", "aibot_subscribe");
        root.putObject("headers").put("req_id", reqId);
        ObjectNode body = root.putObject("body");
        body.put("bot_id", botId);
        body.put("secret", secret);
        return new WecomFrame(root);
    }

    /**
     * 构造心跳帧（开发者 → 企微，每 30 秒一次保活）。
     *
     * @param reqId 开发者生成的唯一请求 id
     * @return 心跳帧
     */
    public static WecomFrame ping(String reqId) {
        ObjectNode root = Mappers.createObjectNode();
        root.put("cmd", "ping");
        root.putObject("headers").put("req_id", reqId);
        return new WecomFrame(root);
    }

    /**
     * 构造流式回复帧（开发者 → 企微，长连接模式下普通文本也走 msgtype=stream）。
     *
     * <p>req_id 必须透传消息回调帧中的 req_id（同一次回调的所有流式刷新共用），
     * stream.id 首次回复时生成并在同一轮次内复用，finish=true 后不可再更新。
     *
     * @param reqId       回调帧透传的 req_id
     * @param streamId    流式消息 id（首次回复时生成，后续复用）
     * @param finish      是否终态收口（true 后消息不可再更新）
     * @param content     全量文本（非增量！），≤20480 字节 UTF-8，支持 Markdown
     * @param feedbackId  反馈 id（可空；非空时用户点赞/点踩会触发 feedback_event）
     * @return 流式回复帧
     */
    public static WecomFrame respondStream(String reqId, String streamId, boolean finish,
                                           String content, String feedbackId) {
        ObjectNode root = Mappers.createObjectNode();
        root.put("cmd", "aibot_respond_msg");
        root.putObject("headers").put("req_id", reqId);
        ObjectNode body = root.putObject("body");
        body.put("msgtype", "stream");
        ObjectNode stream = body.putObject("stream");
        stream.put("id", streamId);
        stream.put("finish", finish);
        // content 可空（协议允许空包 ack 类回复），但流式场景总是有值
        if (content != null) {
            stream.put("content", content);
        }
        // feedback.id 可空；设置了才有反馈事件（tasks 7.10 数据入口）
        if (feedbackId != null && !feedbackId.isBlank()) {
            stream.putObject("feedback").put("id", feedbackId);
        }
        return new WecomFrame(root);
    }

    /**
     * 取命令类型（cmd 字段）。
     *
     * @return cmd 值；缺失返回 null（异常帧，由上层丢弃并告警）
     */
    public String cmd() {
        return textOrNull("cmd");
    }

    /**
     * 取 headers.req_id。
     *
     * @return req_id 值；缺失返回 null
     */
    public String reqId() {
        JsonNode headers = root.get("headers");
        return headers == null ? null : text(headers.get("req_id"));
    }

    /**
     * 取 body 节点。
     *
     * @return body 的 JsonNode；缺失返回 null（如某些纯 ack 帧）
     */
    public JsonNode body() {
        return root.get("body");
    }

    /**
     * 取完整帧根节点（连接管理器转发帧给入站编排器用）。
     *
     * <p>为什么不直接暴露 ObjectNode：调用方只需要只读遍历（按 cmd/eventtype 分发），
     * JsonNode 是只读接口，防止上层误改协议帧。
     *
     * @return 完整帧 JSON 树（只读视图）
     */
    public JsonNode node() {
        return root;
    }

    /**
     * 取响应类帧的错误码（订阅/心跳响应）。
     *
     * @return errcode；缺失视为 0（协议未带错误码的帧按成功处理）
     */
    public int errcode() {
        JsonNode node = root.get("errcode");
        return node == null ? 0 : node.asInt(0);
    }

    /**
     * 取响应类帧的错误信息。
     *
     * @return errmsg；缺失返回 null
     */
    public String errmsg() {
        return textOrNull("errmsg");
    }

    /**
     * 序列化为发送文本。
     *
     * @return 帧的 JSON 字符串
     */
    public String toJson() {
        return Mappers.writeValueAsStringQuietly(root);
    }

    /**
     * 安全取文本字段。
     */
    private String textOrNull(String field) {
        JsonNode node = root.get(field);
        return node == null ? null : text(node);
    }

    /**
     * JsonNode → 文本（缺失/空节点返回 null）。
     */
    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    /**
     * Jackson 工具持有者：全局共享一个 ObjectMapper（线程安全），避免反复创建。
     */
    private static final class Mappers {
        private static final ObjectMapper INSTANCE = new ObjectMapper();

        /**
         * 静默序列化：帧构造都是本代码可控的 ObjectNode，序列化失败属编程错误，
         * 包装成 IllegalStateException 快速暴露。
         */
        static String writeValueAsStringQuietly(ObjectNode node) {
            try {
                return INSTANCE.writeValueAsString(node);
            } catch (Exception e) {
                throw new IllegalStateException("帧序列化失败", e);
            }
        }

        /**
         * 解析 JSON 文本（解析异常由调用方包装）。
         */
        static JsonNode readTree(String json) throws Exception {
            return INSTANCE.readTree(json);
        }

        /**
         * 创建空对象节点。
         */
        static ObjectNode createObjectNode() {
            return INSTANCE.createObjectNode();
        }
    }
}
