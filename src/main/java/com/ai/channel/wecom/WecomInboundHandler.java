package com.ai.channel.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;

/**
 * 渠道入站消息的统一处理入口（tasks 7.3~7.6 的编排者）。
 *
 * <p>长连接回调线程收到帧后的路径：
 * <ol>
 *   <li>命令分发：aibot_msg_callback → 入站处理；feedback_event → 7.10（暂打日志）；</li>
 *   <li>解析为 {@link WecomInboundMessage}（坏帧丢弃，不中断连接）；</li>
 *   <li>msgtype 去重：channel_msg_dedup 表 uk 约束，重复投递直接丢弃（判据「重复
 *       msgid 不产生第二轮」）；</li>
 *   <li>非文本消息（7.5）：按 req_id 回「暂不支持」，不产生轮次；</li>
 *   <li>文本/voice：设置 TenantContext（渠道租户）→ 身份映射（7.4）→ msgid 去重落库
 *       → 经 Kafka 分发到任意实例执行（7.6）。</li>
 * </ol>
 *
 * <p><b>为什么编排逻辑在这里而不是 WsClient</b>：WsClient 是纯协议层（连接/帧/ACK），
 * 不应知道业务概念（身份/去重/轮次）。本类是渠道的「业务网关」，协议事件在此
 * 翻译为业务动作，便于按层测试。
 *
 * <p><b>线程语义</b>：回调发生在 WsClient 的 inner 线程（onFrame 转发），
 * 处理必须轻——身份映射与去重是本地 MySQL 快查询，Kafka 分发是异步生产者，
 * 均不会长时间阻塞心跳线程之外的工作。
 *
 * @author ai-cs-platform
 */
public interface WecomInboundHandler {

    /**
     * 处理一帧入站消息（回调帧或反馈事件帧）。
     *
     * <p>实现必须自行保证：坏帧不抛异常中断连接；重复 msgid 不产生第二轮；
     * 非文本消息有「暂不支持」应答。
     *
     * @param frame 收到的完整帧 JSON
     */
    void handle(JsonNode frame);

    /**
     * 从帧提取命令名（cmd），缺失返回 empty。
     *
     * @param frame 收到的完整帧 JSON
     * @return 命令名；帧无 cmd 字段时返回 Optional.empty()
     */
    static Optional<String> cmdOf(JsonNode frame) {
        JsonNode cmd = frame.get("cmd");
        return cmd == null || cmd.isNull() ? Optional.empty() : Optional.of(cmd.asText());
    }
}
