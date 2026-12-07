package com.ai.channel.wecom;

import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 企微长连接客户端持有器：连接层与推送层之间的解耦桥（tasks §7 编排补全）。
 *
 * <p><b>为什么需要它</b>：{@link WecomWsClient} 的生命周期由
 * {@link WecomConnectionManager} 按租约选主结果动态管理（抢到租约才建连），
 * 而 {@link WecomStreamPusher}/{@link WecomUnsupportedReplier} 是随应用启动
 * 的固定 bean——两者生命周期错位。若推送 bean 直接注入 WsClient，应用启动期
 * （连接尚未建立）根本无法装配。
 *
 * <p><b>语义</b>：holder 里是「当前实例持有的客户端」，仅当本实例是连接主实例时
 * 非 null。待命实例上推送调用拿到 empty，上层按「不推送」处理——这正确对应
 * 7.6 的架构：流式回传事件只在主实例的订阅里（订阅随连接建立），执行实例不推送。
 *
 * <p><b>线程安全</b>：volatile 引用——主实例切换（接管/退位）由连接管理器线程
 * 写入，推送线程读；引用写入是原子的，推送侧要么拿到旧客户端（连接可能已断，
 * send 抛异常由调用方 catch，语义无害）要么拿到 null/新客户端。
 *
 * @author ai-cs-platform
 */
@Component
public class WecomClientHolder {

    /**
     * 当前实例的长连接客户端；null = 本实例不是连接主实例（或渠道未启用）。
     */
    private volatile WecomWsClient client;

    /**
     * 连接管理器在「租约获取成功 + 订阅成功」后写入。
     *
     * @param client 新建的客户端实例
     */
    public void set(WecomWsClient client) {
        this.client = client;
    }

    /**
     * 连接管理器在「退位/停机/断连」后清空。
     */
    public void clear() {
        this.client = null;
    }

    /**
     * 取当前客户端（发送帧用）。
     *
     * @return 客户端存在且未关闭则返回它；否则 empty（调用方按「不发送」处理）
     */
    public Optional<WecomWsClient> current() {
        WecomWsClient c = client;
        // 客户端已关闭（退位后旧引用未清的瞬间）也按无连接处理：不能往死连接发帧
        if (c == null || c.state() == WecomWsClient.State.CLOSED) {
            return Optional.empty();
        }
        return Optional.of(c);
    }
}
