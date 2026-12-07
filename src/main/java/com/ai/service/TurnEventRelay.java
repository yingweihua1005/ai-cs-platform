package com.ai.service;

/**
 * 轮次事件到渠道侧的回传接口（依赖倒置：core 只定义抽象，渠道层实现）。
 *
 * <p><b>背景</b>：轮次执行产生的 delta/terminal 事件原本只发到 SSE 频道
 * （{@code turnEventChannel}），而企微持连接实例订阅的是另一个频道
 * （{@code aics:channel:stream:{botId}}）——两个频道之间没有桥，导致群里收不到
 * 应答。本接口是两者之间的桥：core 在事件发布的唯一出口调用它，由渠道实现
 * 决定如何把事件送到持连接实例。
 *
 * <p><b>为什么放 core 而不是 channel</b>：调用方 {@link TurnEventPublisher}
 * 属于 core 层，按 CONSTITUTION §7.1 的分层约束，core 不得 import
 * {@code com.ai.channel.*}。接口定义在 core、实现放在 channel，是标准的依赖
 * 倒置——以后接飞书/钉钉只需新增实现，core 一行不改。
 *
 * <p><b>多实例语义</b>：实现方 MUST 保证同一 turn 的同一事件只转发一次。
 * 执行实例唯一性由轮次租约 + Kafka 消费组保证（一个 turn 只在一个实例执行），
 * 转发侧不得再引入本地重复；Pub/Sub 广播下若每个实例都转发会导致群里刷屏。
 *
 * <p><b>失败降级</b>：实现抛异常不得阻断轮次主链路（SSE/DB 已送达即算成功），
 * 调用方吞异常并记日志。
 *
 * @author ai-cs-platform
 */
public interface TurnEventRelay {

    /**
     * 回传一条轮次事件到渠道侧。
     *
     * @param turnId  轮次 ID（渠道侧据此反查 req_id / 会话上下文）
     * @param type    事件类型：delta / status / terminal；实现方只处理自己关心的类型
     * @param content 载荷文本（delta 为原文片段，terminal 为状态 JSON）
     */
    void relay(long turnId, String type, String content);
}
