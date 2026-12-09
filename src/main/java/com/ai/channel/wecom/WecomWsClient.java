package com.ai.channel.wecom;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

/**
 * 企微长连接 WebSocket 客户端（tasks 7.2，无官方 Java SDK，按协议自行实现）。
 *
 * <p><b>职责边界</b>：只负责「连接 → 订阅 → 心跳保活 → 断线退避重连 → 帧收发」
 * 协议层，不含任何业务语义（身份映射/去重/节流在上层 WecomChannelService）。
 * 本类暴露两个回调口：{@code onFrame}（收到的每一条帧）、{@code onDown}
 * （连接断开或订阅失败，上层据此复位主实例状态）。
 *
 * <p><b>协议时序</b>（research-wecom-protocol.md §1/§2）：
 * <pre>
 * connect() → onOpen → 发送 aibot_subscribe(botId, secret)
 *   → 等待同 req_id 响应，errcode==0 订阅成功（SUBSCRIBED 状态）
 *   → 心跳线程每 30s 发 ping（等待 errcode==0 响应，超时视为连接失效主动重连）
 * </pre>
 *
 * <p><b>为什么 ACK 用 CompletableFuture 关联</b>：订阅/心跳都有响应帧
 * （headers.req_id 透传），必须等待确认才能判定状态——订阅没确认就认为已连接
 * 属于「假装已连接」，违反 spec「MUST NOT 进入假装已连接状态」。
 *
 * <p><b>退避重连</b>：指数退避（1s 起，×2，封顶 30s），带随机抖动防多实例同时重连
 * 造成连接风暴。重连成功后自动重新订阅（订阅是连接级状态，连接换了必须重订）。
 *
 * @author ai-cs-platform
 */
@Slf4j
public class WecomWsClient {

    /** 客户端状态机：NEW → CONNECTING → SUBSCRIBED →（断开）RECONNECT_SCHEDULED → CONNECTING ... */
    public enum State {
        /** 初始态：尚未发起连接。 */
        NEW,
        /** 连接/订阅进行中。 */
        CONNECTING,
        /** 订阅成功，正在收发心跳。 */
        SUBSCRIBED,
        /** 终态：显式关闭，不再重连。 */
        CLOSED
    }

    /** 协议常量：心跳间隔（官方建议 30s）。 */
    private static final long HEARTBEAT_INTERVAL_MS = 30_000L;

    /** 订阅/心跳 ACK 等待上限：超时视为链路失效。 */
    private static final long ACK_TIMEOUT_MS = 10_000L;

    /** 退避重连的初始延迟与封顶。 */
    private static final long RECONNECT_BASE_MS = 1_000L;
    private static final long RECONNECT_MAX_MS = 30_000L;

    private final String wsUrl;
    private final String botId;
    private final String secret;
    /** 收到每一帧的回调（含订阅响应/心跳响应/消息回调/事件回调，由上层分流）。 */
    private final Consumer<WecomFrame> onFrame;
    /** 连接断开（或订阅失败）回调：上层必须复位状态，避免「无连接还接收派发」。 */
    private final Runnable onDown;

    /** 底层 WebSocket 客户端（Java-WebSocket）。 */
    private volatile Inner inner;
    /** 当前状态。 */
    private volatile State state = State.NEW;
    /** 退避重连调度线程（单线程足够：同一时刻最多一个待重连任务）。 */
    private volatile Thread reconnectThread;
    /** 心跳线程。 */
    private volatile Thread heartbeatThread;
    /** 重连退避指数（每次失败 +1，成功订阅后清零）。 */
    private volatile int backoffExponent = 0;
    /** 关闭标志：close() 后不再自动重连。 */
    private volatile boolean closed = false;

    /**
     * 订阅/心跳响应的等待表：req_id → future。
     *
     * <p>sendAndWait 写入，onMessage 按 req_id 完成并移除。
     * ConcurrentHashMap 保证回调线程与发送线程并发安全。
     */
    private final Map<String, CompletableFuture<WecomFrame>> pendingAcks = new ConcurrentHashMap<>();

    /**
     * 构造客户端。
     *
     * @param wsUrl   长连接地址（wss://openws.work.weixin.qq.com）
     * @param botId   机器人 BotID
     * @param secret  长连接专用 Secret
     * @param onFrame 收帧回调（在 WebSocket IO 线程执行，必须快速返回，重活交给上层异步）
     * @param onDown  断开回调（在 IO/重连线程执行）
     */
    public WecomWsClient(String wsUrl, String botId, String secret,
                         Consumer<WecomFrame> onFrame, Runnable onDown) {
        this.wsUrl = wsUrl;
        this.botId = botId;
        this.secret = secret;
        this.onFrame = onFrame;
        this.onDown = onDown;
    }

    /**
     * 建连并订阅（阻塞直到订阅成功或失败）。
     *
     * <p>同步语义是刻意的：调用方（连接管理器）必须知道「此刻是否真的可收消息」，
     * 异步回调式会让「订阅失败仍视为已连接」的 bug 变得隐蔽。
     *
     * @throws WecomSubscribeException 订阅被拒（凭证错误等 errcode!=0）
     * @throws IllegalStateException   建连/等待响应失败（网络不可达、超时）
     */
    public synchronized void connectAndSubscribe() {
        if (closed) {
            throw new IllegalStateException("客户端已关闭，不能再连接");
        }
        state = State.CONNECTING;
        // 每次连接新建 Inner（Java-WebSocket 的 WebSocketClient 不可重连复用）
        Inner current = new Inner(URI.create(wsUrl));
        this.inner = current;
        try {
            // connectBlocking：握手完成（或失败）才返回，失败抛异常
            if (!current.connectBlocking()) {
                throw new IllegalStateException("WebSocket 握手失败: " + wsUrl);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("建连被中断", e);
        }
        // 关闭竞态复查：握手期间 close() 被调用，则放弃订阅
        if (closed) {
            throw new IllegalStateException("客户端在连接期间被关闭");
        }
        // 握手成功 → 发订阅帧并等待 ACK
        WecomFrame ack = sendAndWait(WecomFrame.subscribe(newReqId(), botId, secret));
        if (ack.errcode() != 0) {
            // 凭证错误等：明确抛出，绝不进入「假装已连接」（spec 快速失败场景）
            throw new WecomSubscribeException(
                    "订阅失败 errcode=" + ack.errcode() + " errmsg=" + ack.errmsg());
        }
        state = State.SUBSCRIBED;
        backoffExponent = 0;
        startHeartbeat();
        log.info("企微长连接订阅成功：botId={} url={}", botId, wsUrl);
    }

    /**
     * 发送流式回复帧（fire-and-forget：无 ACK 要求，失败靠连接层重连兜底）。
     *
     * @param frame 已构造的回复帧
     */
    public void send(WecomFrame frame) {
        Inner current = inner;
        if (current == null || state != State.SUBSCRIBED) {
            throw new IllegalStateException("连接未就绪（state=" + state + "），不能发送");
        }
        String json = frame.toJson();
        current.send(json);
    }

    /**
     * 发送帧并等待同 req_id 的响应（订阅/心跳专用）。
     *
     * @param frame 请求帧
     * @return 响应帧
     * @throws IllegalStateException 超时或发送失败
     */
    private WecomFrame sendAndWait(WecomFrame frame) {
        CompletableFuture<WecomFrame> future = new CompletableFuture<>();
        pendingAcks.put(frame.reqId(), future);
        try {
            Inner current = inner;
            if (current == null) {
                throw new IllegalStateException("连接不存在");
            }
            current.send(frame.toJson());
            // ACK 超时：链路抖动或服务端异常，按失败处理（订阅失败→异常；心跳失败→重连）
            return future.get(ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("等待 ACK 超时（" + ACK_TIMEOUT_MS + "ms）: " + frame.cmd());
        } catch (Exception e) {
            throw new IllegalStateException("发送/等待失败: " + frame.cmd(), e);
        } finally {
            pendingAcks.remove(frame.reqId());
        }
    }

    /**
     * 优雅关闭：停心跳、停重连、断开底层连接。close 后不再自动重连。
     *
     * <p>为什么用异步 close 而不是 closeBlocking：closeBlocking 会等服务端的关闭握手
     * 回应，对端异常（不回 Close 帧、TCP 半开）时会永久阻塞——关闭动作绝不能反过来
     * 把调用线程挂死。底层线程在 Close 帧发出/TCP 关闭后自行退出。
     */
    public synchronized void close() {
        closed = true;
        state = State.CLOSED;
        stopThread(heartbeatThread);
        heartbeatThread = null;
        stopThread(reconnectThread);
        reconnectThread = null;
        Inner current = inner;
        if (current != null) {
            try {
                // 异步关闭：发 Close 帧并断 TCP，不等待对端回应
                current.close();
            } catch (Exception e) {
                log.warn("关闭底层连接异常（忽略）：{}", e.getMessage());
            }
        }
        log.info("企微长连接客户端已关闭：botId={}", botId);
    }

    /**
     * 当前连接状态。
     *
     * @return 状态枚举
     */
    public State state() {
        return state;
    }

    /**
     * 生成协议 req_id：前缀 + 随机值，仅要求唯一（协议无格式约束）。
     */
    private static String newReqId() {
        return "aics-" + UUID.randomUUID().toString().substring(0, 12);
    }

    /**
     * 启动心跳线程：每 30s 发 ping 并等 ACK；失败按「连接失效」触发重连。
     *
     * <p>心跳失败=连接已不可用（服务端踢掉/网络断开）。此时主动 close 底层连接
     * 并走 onDown → 上层触发重连，避免「TCP 半开连接上继续发帧全部静默丢失」。
     */
    @SuppressWarnings("PMD.AvoidManuallyCreateThreadRule")
    private void startHeartbeat() {
        stopThread(heartbeatThread);
        heartbeatThread = new Thread(() -> {
            try {
                while (!closed && state == State.SUBSCRIBED) {
                    Thread.sleep(HEARTBEAT_INTERVAL_MS);
                    if (closed || state != State.SUBSCRIBED) {
                        return;
                    }
                    try {
                        sendAndWait(WecomFrame.ping(newReqId()));
                    } catch (RuntimeException e) {
                        // 心跳失败：连接失效，触发断开处理（重连由 onDown 链路负责）
                        log.warn("企微心跳失败，判定连接失效：botId={} err={}", botId, e.getMessage());
                        handleDown("心跳失败");
                        return;
                    }
                }
            } catch (InterruptedException e) {
                // close() 中断心跳线程：正常退出路径
                Thread.currentThread().interrupt();
            }
        }, "wecom-heartbeat-" + botId);
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
    }

    /**
     * 连接失效统一入口：复位状态 → 通知上层 → 自动重连（未 close 时）。
     *
     * @param reason 断开原因（日志用）
     */
    private void handleDown(String reason) {
        boolean wasSubscribed = state == State.SUBSCRIBED;
        state = State.CONNECTING;
        stopThread(heartbeatThread);
        heartbeatThread = null;
        log.warn("企微长连接断开：botId={} reason={} 已订阅={}", botId, reason, wasSubscribed);
        // 上层复位：清理「已连接」假设（如停派发、清轮次绑定）
        try {
            onDown.run();
        } catch (Exception e) {
            log.warn("onDown 回调异常（忽略，继续重连）：{}", e.getMessage());
        }
        if (!closed) {
            scheduleReconnect();
        }
    }

    /**
     * 指数退避重连：延迟 = base × 2^exponent（封顶 30s）+ 抖动。
     *
     * <p>为什么加抖动：主实例切换瞬间，多实例同时进入重连（或主备同时抢建连），
     * 无抖动会同时打到服务端形成连接风暴。
     */
    @SuppressWarnings("PMD.AvoidManuallyCreateThreadRule")
    private void scheduleReconnect() {
        long delay = Math.min(RECONNECT_BASE_MS * (1L << Math.min(backoffExponent, 5)), RECONNECT_MAX_MS);
        // 抖动 ±20%：避免多线程精确同刻重连
        long jitter = (long) (delay * (Math.random() * 0.4 - 0.2));
        long finalDelay = Math.max(200L, delay + jitter);
        backoffExponent++;
        stopThread(reconnectThread);
        reconnectThread = new Thread(() -> {
            try {
                Thread.sleep(finalDelay);
                if (closed) {
                    return;
                }
                log.info("企微长连接退避重连：botId={} delay={}ms", botId, finalDelay);
                connectAndSubscribe();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                // 重连失败：再退避一轮（connectAndSubscribe 抛出的失败回到这里）
                log.warn("企微重连失败（继续退避）：botId={} err={}", botId, e.getMessage());
                handleDown("重连失败: " + e.getMessage());
            }
        }, "wecom-reconnect-" + botId);
        reconnectThread.setDaemon(true);
        reconnectThread.start();
    }

    /**
     * 停止线程（中断并等待退出，最多 2s）。
     */
    private static void stopThread(Thread thread) {
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Java-WebSocket 内部实现：只做「IO 事件 → 帧事件」转换，无业务逻辑。
     */
    private final class Inner extends WebSocketClient {

        private Inner(URI uri) {
            super(uri);
            // 连接超时：10s 建不上即失败（外层转重连退避）
            setConnectionLostTimeout(0); // 禁用库内心跳（自己实现协议级 ping）
        }

        /**
         * 握手成功：记录日志（订阅在 connectAndSubscribe 里做）。
         */
        @Override
        public void onOpen(ServerHandshake handshake) {
            log.info("企微 WebSocket 握手成功：botId={} httpStatus={}", botId, handshake.getHttpStatus());
        }

        /**
         * 收到文本帧：先看是否是等待中的 ACK（按 req_id 完成 future），
         * 不是则转交上层 onFrame（消息/事件回调）。
         */
        @Override
        public void onMessage(String message) {
            WecomFrame frame;
            try {
                frame = WecomFrame.parse(message);
            } catch (IllegalArgumentException e) {
                // 非协议帧：记录告警丢弃，不中断连接（服务端可能发探活等非标准帧）
                log.warn("收到非协议帧（丢弃）：botId={} raw={}", botId, abbreviate(message));
                return;
            }
            CompletableFuture<WecomFrame> future = pendingAcks.remove(frame.reqId());
            if (future != null) {
                // ACK 帧：完成等待者
                future.complete(frame);
                return;
            }
            // 业务帧（消息/事件回调）：交给上层
            try {
                onFrame.accept(frame);
            } catch (Exception e) {
                // 上层处理异常不得影响连接（消息级失败≠链路失败）
                log.error("onFrame 处理异常（连接保持）：botId={}", botId, e);
            }
        }

        /**
         * 连接关闭（服务端踢/网络断/主动 close）。
         */
        @Override
        public void onClose(int code, String reason, boolean remote) {
            // closed=true 的主动关闭不需要走重连链路
            if (!closed) {
                handleDown("onClose code=" + code + " remote=" + remote + " reason=" + reason);
            }
        }

        /**
         * IO 错误：日志即可；真正的断开判定交给 onClose（库保证错误后必回调 onClose）。
         */
        @Override
        public void onError(Exception ex) {
            if (!closed) {
                log.warn("企微 WebSocket IO 错误：botId={}", botId, ex);
            }
        }
    }

    /**
     * 日志用消息截断（防超长帧刷爆日志）。
     */
    private static String abbreviate(String s) {
        return s == null || s.length() <= 256 ? s : s.substring(0, 256) + "...";
    }

    /**
     * 订阅失败专用异常：与一般网络失败区分（凭证错误重连也不会成功，需要上层告警升级）。
     */
    public static final class WecomSubscribeException extends RuntimeException {

        private WecomSubscribeException(String message) {
            super(message);
        }
    }
}
