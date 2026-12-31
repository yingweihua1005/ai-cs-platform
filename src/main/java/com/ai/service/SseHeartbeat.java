package com.ai.service;

import com.ai.config.AiCsProperties;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 心跳工具（tasks 2.6）：per-connection 保活帧，防中间代理掐断空闲连接。
 *
 * <p><b>定位与边界</b>（重要——心跳是传输层行为，不是业务事件）：
 * <ul>
 *   <li><b>不占业务 seq</b>：seq 固定 0。业务 seq 是 Redis INCR 的断线续读游标，
 *       心跳占 seq 会污染 {@code after=N} 补漏语义，导致真实事件被误判已推送而漏发；</li>
 *   <li><b>不落 turn_event</b>：心跳只对本连接有意义，落库会把成百上千条心跳
 *       在断线续读时重放给前端；</li>
 *   <li><b>不走 Redis Pub/Sub</b>：执行与连接可在不同 Pod（分离式链路），
 *       但心跳始终由持有连接的 Pod 本地发送，无需跨实例广播。</li>
 * </ul>
 * 因此心跳天然多实例安全：N 个 Pod 各自维护自己连接的心跳，零共享状态、零协调。
 *
 * <p><b>帧格式</b>：复用 {@link com.ai.dto.TurnEvent} 已预留的 type=heartbeat，
 * seq=0 —— 前端判断为 {@code ev.seq > maxSeq}（maxSeq 初值 0），0 &gt; 0 为假，
 * 天然不推进游标，前端零改动。
 *
 * <p><b>失败语义</b>：发送异常 = 对端已断，任务内部记 debug 日志后抛出——利用 JDK
 * ScheduledThreadPoolExecutor 的文档行为（固定延迟任务抛异常仅抑制本任务的后续执行，
 * 其他连接的心跳任务不受影响），实现"发送失败即停止本连接心跳"；连接清理交给
 * 既有 onCompletion / onError 收口，不影响轮次执行。
 *
 * <p><b>调度器</b>：共享单例 2 线程池（命名 + daemon），与 @Scheduled 全局池隔离
 * （心跳是连接级轻任务，不与记忆归档等全局周期任务互相拖累）；daemon 线程
 * 应用停机不阻塞。每条连接恰好一个 ScheduledFuture，cancel 幂等可重入。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
public class SseHeartbeat {

    /** 共享调度池：心跳任务极轻（15s 一次 send），2 线程足够高并发订阅。 */
    private final ScheduledExecutorService scheduler;

    /** 心跳间隔（毫秒），来自 ai.cs.capacity.sse-heartbeat-ms（已存在且有启动校验）。 */
    private final long heartbeatMs;
    private final boolean evaluation;

    /**
     * 构造：读配置建池。间隔配置非法时启动校验已拦截（fail-fast），此处不再重复校验。
     */
    @SuppressWarnings("PMD.ThreadPoolCreationRule")
    public SseHeartbeat(AiCsProperties properties) {
        this.evaluation = properties.getEvaluation().isEnabled();
        this.heartbeatMs = properties.getCapacity().getSseHeartbeatMs();
        // 命名线程 + daemon：日志可辨识；停机不阻塞 JVM 退出
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 为一条 SSE 连接启动心跳。
     *
     * <p>调用时机：emitter 建成后、返回给 Controller 之前。返回的 ScheduledFuture
     * 由调用方持有，在任意收口点（terminal 推送后 / onCompletion / onTimeout /
     * onError）传给 {@link #cancel(ScheduledFuture)} 取消。
     *
     * @param emitter SSE 连接句柄
     * @param turnId   轮次 ID（仅用于日志与帧内容，不参与任何共享状态）
     * @return 心跳任务句柄；传给 {@link #cancel(ScheduledFuture)} 取消
     */
    public ScheduledFuture<?> start(SseEmitter emitter, long turnId) {
        return start(emitter, turnId, null);
    }

    /** 评测订阅最长五秒重新核权一次。核权失败立即关闭并停止订阅。 */
    public ScheduledFuture<?> start(SseEmitter emitter, long turnId, Runnable check) {
        long period = evaluation ? Math.min(heartbeatMs, 5000L) : heartbeatMs;
        return scheduler.scheduleWithFixedDelay(() -> {
            try {
                if (evaluation && check != null) {
                    check.run();
                }
                // 心跳帧：seq=0（不推进前端游标），payload 为空串保持结构统一
                emitter.send(SseEmitter.event().name("heartbeat")
                        .data(new com.ai.dto.TurnEvent(turnId, 0L, com.ai.dto.TurnEvent.TYPE_HEARTBEAT, "")));
            } catch (Exception e) {
                // 对端已断（典型：浏览器关页/网络切换）：连接清理由既有
                // onCompletion/onError 收口负责，这里不上抛重试；利用 JDK
                // ScheduledThreadPoolExecutor 的文档行为——固定延迟任务抛异常时
                // 仅抑制【本任务】的后续执行（其他连接的心跳不受影响），
                // 实现"发送失败即停止本连接心跳"的自取消语义。
                if (evaluation) {
                    emitter.complete();
                }
                log.debug("SSE heartbeat send failed (client gone), stop heartbeating: turnId={} err={}",
                        turnId, e.getClass().getSimpleName());
                throw new IllegalStateException("sse heartbeat client gone", e);
            }
        }, period, period, TimeUnit.MILLISECONDS);
    }

    /**
     * 取消心跳任务：幂等，可在多个收口点重复调用。
     *
     * <p>cancel(false) 不中断正在执行的 send，避免打断其他连接的心跳发送。
     *
     * @param future start 返回的任务句柄；null 安全（调用方未启动过心跳）
     */
    public void cancel(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    /** 应用停机：释放调度池（daemon 线程本不阻塞，此处为整洁关闭）。 */
    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }
}
