package com.ai.channel.wecom;

/**
 * 企微渠道的轮次分发事件（Kafka aics.turn.dispatch 的消息体）。
 *
 * <p>连接实例（主实例）解析入站消息后打包本事件投递到 Kafka，任意实例的
 * Consumer 消费并调 {@code TurnService.submit} 执行轮次——「持连接的实例」
 * 与「执行的实例」解耦（wecom-channel spec：连接实例与执行实例解耦）。
 *
 * <p><b>字段设计</b>：只带执行必需的最小信息。userId/sessionId 是连接实例
 * 已解析好的身份映射结果（消费实例不必重复查 channel_identity——幂等且省一次
 * 查询，但消费实例仍会走 TurnService 的幂等/限流/租约全链路，不绕过任何安全检查）。
 * reqId/chatId 用于流式回传关联与诊断日志。
 *
 * @author ai-cs-platform
 */
public record WecomTurnDispatchEvent(

        /** 消息去重键（msgid）：消费实例记日志与追踪用（去重已在连接实例完成）。 */
        String msgId,

        /** 原始回调 req_id：流式回复必须透传（7.7 映射写入方）。 */
        String reqId,

        /** 群聊 chatid；单聊空串（回传与日志定位用）。 */
        String chatId,

        /** 会话类型 single / group。 */
        String chatType,

        /** 平台数字主账号 ID（身份映射结果，platform_user.id 的字符串形式）。 */
        String userId,

        /** 内部会话 ID（身份映射结果，续接会话）。 */
        Long sessionId,

        /** 用户提问正文（群聊已去 @前缀；voice 已转写）。 */
        String message
) {
}
