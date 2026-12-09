package com.ai.channel.wecom;

import com.ai.channel.ChannelConnectionLease;
import com.ai.config.AiCsProperties;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 企微长连接管理器：分布式选主 + 建连编排（tasks 7.1 上层闭环、7.11 前置）。
 *
 * <p><b>编排生命周期</b>（把 §7 各组件串成完整链路）：
 * <pre>
 * 循环（每 pollIntervalMs 一轮）：
 *   待命态：tryAcquire 失败 → 继续待命（不建连——官方约束同一 Bot 只能一条长连接）
 *          tryAcquire 成功 → 成为候选主
 *   候选主：new WecomWsClient → connectAndSubscribe（阻塞）
 *          ├─ 成功 → holder.set(client) + 订阅流回传 + 启动租约看门狗 → 主实例态
 *          ├─ 订阅被拒（WecomSubscribeException，凭证错误）→ 明确告警 + 释放租约 → 回待命
 *          └─ 网络失败 → 释放租约 → 回待命（下轮重试，天然退避）
 *   主实例态：看门狗 onLeaseLost → 断连 + holder.clear + pusher.unsubscribe → 回待命
 * </pre>
 *
 * <p><b>选主与建连的关系</b>（为什么轮询而不是事件驱动）：租约互斥保证「同一时刻
 * 至多一个实例尝试建连」，但建连本身可能失败——失败后必须释放租约让其他实例有
 * 机会接管，若事件驱动（监听租约过期）会引入对 TTL 的隐式依赖；轮询语义简单
 * （每 pollIntervalMs 检查一次「我是不是主」），接管窗口 = pollIntervalMs + 建连耗时。
 *
 * <p><b>双主防线</b>：三层——① SET NX 保证只有一个 tryAcquire 成功；② 看门狗续期
 * 失败（token 被顶替）立即断连退位；③ 企微服务端自身约束「同一 Bot 只能一条有效
 * 长连接」（新连接顶掉旧连接）作为最终兜底。三层任一生效都不会出现双连接双推送。
 *
 * <p><b>为什么不用 @PostConstruct 启动循环</b>：管理器线程是 daemon 线程 + 渠道
 * 开关 {@code ai.cs.wecom.enabled} 条件装配——渠道关闭时本 bean 不创建，本地
 * 只跑 HTTP + SSE 链路的场景零开销。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "ai.cs.wecom.enabled", havingValue = "true")
public class WecomConnectionManager {

    /** 管理器状态：待命（未持租约）/ 主实例（持连接）。 */
    private enum Phase {
        /** 未持有租约：轮询等待接管。 */
        STANDBY,
        /** 持有租约并维护 WS 连接。 */
        PRIMARY
    }

    /** 租约 TTL：30s。看门狗按 ttl/3（10s）续期，单次失败仍有 20s 缓冲。 */
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);

    /** 选主轮询间隔：3s。决定备实例接管窗口（kill 主实例后最长 3s + 建连耗时接管）。 */
    private static final long POLL_INTERVAL_MS = 3_000L;

    private final ChannelConnectionLease lease;
    private final WecomClientHolder clientHolder;
    private final WecomStreamPusher streamPusher;
    private final WecomStreamRelay streamRelay;
    private final WecomInboundProcessor inboundProcessor;
    private final AiCsProperties properties;

    /** 当前阶段（可观测：日志与诊断用）。 */
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.STANDBY);
    /** 当前持有的租约 token（主实例态非 null；续期/释放必须携带）。 */
    private volatile String leaseToken;
    /** 当前持有的客户端实例（主实例态非 null；退位时断连）。 */
    private volatile WecomWsClient client;
    /** 管理器线程：run 循环体。daemon——不阻止 JVM 退出（优雅停机走 @PreDestroy）。 */
    private volatile Thread managerThread;
    /** 租约看门狗（主实例态非 null）。 */
    private volatile ChannelConnectionLease.Watchdog watchdog;
    /** 停机标志：置位后循环退出、不再重连。 */
    private volatile boolean shutdown;

    /**
     * 构造管理器：注入选主、推送、回传与配置组件。
     *
     * <p>依赖方向说明：Processor → Replier/Dispatcher/Identity → Holder 均不反向
     * 依赖本管理器，构造器直接注入无装配环。
     */
    public WecomConnectionManager(ChannelConnectionLease lease,
                                  WecomClientHolder clientHolder,
                                  WecomStreamPusher streamPusher,
                                  WecomStreamRelay streamRelay,
                                  WecomInboundProcessor inboundProcessor,
                                  AiCsProperties properties) {
        this.lease = lease;
        this.clientHolder = clientHolder;
        this.streamPusher = streamPusher;
        this.streamRelay = streamRelay;
        this.inboundProcessor = inboundProcessor;
        this.properties = properties;
    }

    /**
     * 启动管理器循环（Spring 容器启动完成后由 @PostConstruct 语义调用）。
     *
     * <p>线程模型：单 daemon 线程串行执行「抢租约→建连→守着」；建连阻塞期间
     * 循环自然暂停（不需要并发选主——同一实例同一时刻只有一个连接尝试）。
     */
    @jakarta.annotation.PostConstruct
    @SuppressWarnings("PMD.AvoidManuallyCreateThreadRule")
    public void start() {
        String botId = properties.getWecom().getBotId();
        managerThread = new Thread(() -> runLoop(botId), "wecom-conn-manager-" + botId);
        managerThread.setDaemon(true);
        managerThread.start();
        log.info("企微连接管理器已启动：botId={} pollIntervalMs={} leaseTtl={}s",
                botId, POLL_INTERVAL_MS, LEASE_TTL.toSeconds());
    }

    /**
     * 管理器主循环：待命轮询抢租约 → 抢到即建连 → 建连失败释放回待命。
     *
     * <p>主实例态不在此循环驻留：建连成功后循环内阻塞等待「退位信号」
     * （onLeaseLost 回调或停机），退位后返回循环头部重新待命。
     */
    private void runLoop(String botId) {
        while (!shutdown) {
            // ---- 待命态：尝试抢租约 ----
            if (phase.get() == Phase.STANDBY) {
                String token = lease.tryAcquire(botId, LEASE_TTL);
                if (token == null) {
                    // 他人是主：睡一个轮询周期后重试（接管窗口的上界来源）
                    sleepQuietly(POLL_INTERVAL_MS);
                    continue;
                }
                leaseToken = token;
                if (!becomePrimary(botId)) {
                    // 建连失败：释放租约回待命（其他实例可在下轮接管）
                    lease.release(botId, leaseToken);
                    leaseToken = null;
                    sleepQuietly(POLL_INTERVAL_MS);
                }
                // becomePrimary 成功时在内部驻留直到退位，退位后 phase 已回 STANDBY，
                // 立即进入下一轮（给其他实例公平的抢租约窗口：本实例不 sleep）
            } else {
                // 理论不可达（PRIMARY 在 becomePrimary 内驻留）：防御性等待
                sleepQuietly(POLL_INTERVAL_MS);
            }
        }
        log.info("企微连接管理器循环退出：botId={}", botId);
    }

    /**
     * 建连并进入主实例态：阻塞直到退位（租约丢失/连接断开/停机）。
     *
     * @return true=已正常退位（含停机）；false=建连失败（未进入主实例态）
     */
    private boolean becomePrimary(String botId) {
        AiCsProperties.Wecom wc = properties.getWecom();
        WecomWsClient newClient = new WecomWsClient(
                wc.getWsUrl(), wc.getBotId(), wc.getSecret(),
                // 收帧回调：转交入站编排器
                this::onFrame,
                // 断开回调：退位（不主动重连——重连由选主循环统一裁决）
                this::onConnectionDown);
        try {
            // 阻塞式订阅：凭证错误抛 WecomSubscribeException，网络错误抛 IllegalStateException
            newClient.connectAndSubscribe();
        } catch (WecomWsClient.WecomSubscribeException e) {
            // 订阅被拒（凭证错误/账号问题）：重连也不会成功，明确告警升级而非静默重试
            log.error("企微订阅被拒（凭证类错误，请检查 BotID/Secret），回退待命：botId={} err={}",
                    botId, e.getMessage());
            return false;
        } catch (Exception e) {
            // 网络类失败：下轮重试（选主循环天然退避），不需要指数退避——租约竞争已是节流
            log.warn("企微建连失败（下轮重试）：botId={} err={}", botId, e.getMessage());
            return false;
        }

        // ---- 建连成功：进入主实例态 ----
        this.client = newClient;
        clientHolder.set(newClient);
        // 订阅流回传频道（幂等：重连后再次调用无害——推器内部有 subscribed 防重入）
        streamPusher.subscribe();
        phase.set(Phase.PRIMARY);
        log.info("企微长连接已建立，本实例成为连接主实例：botId={}", botId);

        // 启动租约看门狗：续期失败（被顶替）→ 退位回调，杜绝双主双推送
        watchdog = lease.startWatchdog(botId, leaseToken, LEASE_TTL,
                LEASE_TTL.toMillis() / 3, this::onLeaseLost);

        // 驻留等待退位信号：租约丢失 / 底层断连（onDown）/ 停机
        awaitDemotion();
        return true;
    }

    /**
     * 驻留等待退位：轮询检查（简化信号机制——退位是罕见事件，500ms 轮询足够）。
     *
     * <p>退出条件：phase 回到 STANDBY（onLeaseLost/onConnectionDown 已处理退位）
     * 或进程停机。
     */
    private void awaitDemotion() {
        while (phase.get() == Phase.PRIMARY && !shutdown) {
            sleepQuietly(500L);
        }
    }

    /**
     * 租约丢失回调（看门狗线程执行）：本实例已被其他实例顶替，立即断连退位。
     *
     * <p>防双主的关键路径：续期失败 = 有实例已 SET NX 抢走租约 = 它即将建连；
     * 本实例若不断连，两实例同时持连接（企微会互踢，产生连接抖动风暴）。
     */
    private void onLeaseLost() {
        log.warn("企微连接租约丢失，立即断连退位：botId={}", properties.getWecom().getBotId());
        demote("lease-lost");
    }

    /**
     * 底层连接断开回调（WsClient IO 线程执行）：连接已不可用，释放主身份退位。
     *
     * <p>注意：这里不主动重连——WsClient 内部有自身退避重连，但管理器选主语义
     * 要求「重连前重新抢租约」（连接断开期间租约可能已被抢走）。因此断开后
     * 退位，让选主循环统一裁决「谁再来建连」。
     */
    private void onConnectionDown() {
        log.warn("企微长连接断开，释放主身份退位：botId={}", properties.getWecom().getBotId());
        demote("connection-down");
    }

    /**
     * 收帧回调（WsClient IO 线程执行）：全部业务帧转交入站编排器。
     *
     * <p>ACK 帧（订阅/心跳响应）已在 WsClient 内部按 req_id 关联消费，不会到达
     * 这里——到达的一定是业务帧（消息回调/事件回调）。
     */
    private void onFrame(WecomFrame frame) {
        // 编排器自身保证：坏帧丢弃、单帧失败不影响连接（见 WecomInboundProcessor）
        inboundProcessor.handle(frame.node());
    }

    /**
     * 退位统一入口：断连 + 清 holder + 停看门狗 + 停订阅 + 回待命态。
     *
     * <p>幂等：多个退位来源并发触发（租约丢失与连接断开几乎同时）时，
     * CAS 保证退位动作只执行一次。
     *
     * @param reason 退位原因（日志用）
     */
    private void demote(String reason) {
        // CAS 防重入：只有第一个触发者执行退位动作
        if (!phase.compareAndSet(Phase.PRIMARY, Phase.STANDBY)) {
            return; // 已被其他线程退位
        }
        // 1) 停看门狗（先停：防止退位过程中续期又触发 onLeaseLost）
        ChannelConnectionLease.Watchdog w = watchdog;
        watchdog = null;
        if (w != null) {
            w.stop();
        }
        // 2) 断开底层连接（close 后 WsClient 不再自动重连）
        WecomWsClient c = client;
        client = null;
        if (c != null) {
            try {
                c.close();
            } catch (Exception e) {
                log.warn("退位断连异常（忽略）：{}", e.getMessage());
            }
        }
        // 3) 清 holder：推送侧立刻感知「本实例无连接」（防退位窗口期往死连接推帧）
        clientHolder.clear();
        // 4) 退订流回传频道（订阅随连接走，本实例不再是主）
        streamPusher.unsubscribe();
        log.info("已退位回待命态：botId={} reason={}", properties.getWecom().getBotId(), reason);
    }

    /**
     * 优雅停机：置停机标志 → 退位（主动释放租约让备实例立即接管，不必等 TTL）。
     */
    @PreDestroy
    public void shutdown() {
        shutdown = true;
        // 先退位（断连 + 清 holder），再释放租约（备实例下轮轮询立即接管）
        demote("shutdown");
        if (leaseToken != null) {
            lease.release(properties.getWecom().getBotId(), leaseToken);
            leaseToken = null;
        }
        Thread t = managerThread;
        if (t != null) {
            t.interrupt();
        }
        log.info("企微连接管理器已停机：botId={}", properties.getWecom().getBotId());
    }

    /**
     * 可中断的安静睡眠（循环节奏控制）：中断按停机处理。
     */
    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 当前管理器阶段（可观测）。
     */
    public Phase currentPhase() {
        return phase.get();
    }
}
