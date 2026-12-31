package com.ai.agent;

import io.agentscope.harness.agent.HarnessAgent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 本进程内「正在执行的轮次 → SDK 执行句柄」注册表（tasks 2.10）。
 *
 * <p><b>定位与多实例边界</b>：这是<b>进程内执行凭证</b>，不是需要跨实例一致的共享业务状态——
 * 它指向"本 JVM 内正在跑的那个 Flux/agent 实例"，本质上和 SDK 自己的
 * {@code AgentBase.runningCalls}（进程内 ConcurrentHashMap）同性质。真正的<b>取消意图</b>
 * 在 Redis（标志 + Pub/Sub，跨实例共享），本表只回答一个问题：广播到达本 Pod 后，
 * 本 Pod 是否正在执行该 turnId，若是，用哪个 agent + 哪个 session 键去调 SDK 中断。
 *
 * <p><b>为什么不违反"无 JVM 全局态"红线</b>：CONSTITUTION §5 禁止的是"需要全局一致的
 * 状态放进程内存"。本表的每个条目生命周期 = 一次轮次执行（进入 streamAgent 注册、收口注销），
 * 不承载跨请求的计数/窗口/去重；即便某 Pod 崩了，它进程内的表随进程消失，其它 Pod 的取消
 * 仍靠 Redis 标志 + 各自轮询兜底，不依赖本表的完整性。
 *
 * <p><b>并发</b>：混合轮一个 turnId 可能有多个并行分支（不同 sessionKey），用
 * {@code Map<turnId, Map<sessionKey, Handle>>} 容纳；取消时对该 turn 的全部句柄逐一中断。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class RunningTurnRegistry {

    /** turnId → (sessionKey → 执行句柄)。并发 map，注册/注销/中断三方线程安全。 */
    private final Map<Long, Map<String, ExecutionHandle>> running = new ConcurrentHashMap<>();

    /**
     * 注册一个执行句柄（streamAgent 进入时调用）。
     *
     * <p>同一 turnId 的多个分支用不同 sessionKey 区分；主 Agent 与领域 Agent 的句柄
     * 各自持有自己的 target，取消时精确中断到对应执行。
     *
     * @param turnId     轮次 ID
     * @param sessionKey 会话键（主轮=String.valueOf(sessionId)；混合分支=sessionId:turnId:分支序号）
     * @param target     正在执行该分支的 agent 实例
     * @param userKey    SDK 中断键的用户段（tenantId:userId）
     */
    public void register(long turnId, String sessionKey, HarnessAgent target, String userKey) {
        registerInterrupt(turnId, sessionKey, () -> target.interrupt(userKey, sessionKey));
    }

    /** 将独立专员的协作式中断绑定到本轮，分支结束时调用 unregister。 */
    public void registerInterrupt(long turnId, String sessionKey, Runnable interrupt) {
        // 容量 4：单轮分支数上限（主轮 + 最多 3 混合分支），避免运行期 rehash
        running.compute(turnId, (id, branches) -> {
            Map<String, ExecutionHandle> handles = branches == null ? new ConcurrentHashMap<>(4) : branches;
            handles.put(sessionKey, new ExecutionHandle(interrupt, sessionKey));
            return handles;
        });
    }

    /**
     * 注销一个执行句柄（streamAgent 收口时调用，无论成功/失败/取消）。
     *
     * <p>某分支注销后若该 turnId 已无其它分支，移除整组——避免长期残留。
     *
     * @param turnId     轮次 ID
     * @param sessionKey 会话键
     */
    public void unregister(long turnId, String sessionKey) {
        // 与注册一起按 turnId 原子更新，最后一个分支结束时不能误移除新注册分支。
        running.computeIfPresent(turnId, (id, branches) -> {
            branches.remove(sessionKey);
            return branches.isEmpty() ? null : branches;
        });
    }

    /**
     * 中断本进程内指定轮次的全部执行分支（Pub/Sub 回调线程调用）。
     *
     * <p>对每分支调 SDK 的 {@code target.interrupt(userKey, sessionKey)}——这是协作式信号，
     * 只置位 SDK 的 InterruptControl flag，执行线程在下一个 checkpoint 响应并收口。
     * 本方法<b>不直接停 Flux</b>（那样会跳过 handleInterrupt 的 tool_use 清理与状态保存）。
     *
     * <p>找不到句柄时返回 false（本 Pod 不执行该轮次，或已收口）——调用方据此记日志，
     * 属于正常情况（多 Pod 下取消广播会到达所有 Pod，只有执行方命中）。
     *
     * @param turnId 轮次 ID
     * @return true=本进程命中并至少中断了一个分支
     */
    public boolean interrupt(long turnId) {
        Map<String, ExecutionHandle> branches = running.get(turnId);
        if (branches == null || branches.isEmpty()) {
            return false;
        }
        boolean hit = false;
        for (ExecutionHandle handle : branches.values()) {
            try {
                handle.interrupt().run();
                hit = true;
                log.info("SDK 中断信号已触发：turnId={} sessionKey={}", turnId, handle.sessionKey());
            } catch (Exception e) {
                // 单个分支中断失败不影响其它分支：SDK 中断是 best-effort 信号，
                // 真正的停止由事件循环轮询 Redis 标志兜底。
                log.warn("SDK 中断触发失败（轮询将兜底）：turnId={} sessionKey={} err={}",
                        turnId, handle.sessionKey(), e.getClass().getSimpleName());
            }
        }
        return hit;
    }

    /** 执行句柄：持有一个分支中断所需的全部本地引用。 */
    private record ExecutionHandle(Runnable interrupt, String sessionKey) {
    }
}
