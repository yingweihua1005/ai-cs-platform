package com.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 轮次事件：SSE 推送与 turn_event 落库的统一载体（tasks 2.4/2.6/2.7）。
 *
 * <p>事件通过两条路径送达调用方：
 * <ol>
 *   <li>实时：发布到 Redis Pub/Sub 频道，SSE 实例订阅后推给前端；</li>
 *   <li>兜底：落 turn_event 表，断线重连时用 {@code after=seq} 续读补漏。</li>
 * </ol>
 * 两条路径用同一个对象与同一个 seq，保证不重不漏（seq 由 Redis INCR 全局生成）。
 *
 * <p>type 约定：delta（文本增量）/ status（状态变更）/ terminal（终态）/ heartbeat（心跳）。
 *
 * @author ai-cs-platform
 */
@Data
@AllArgsConstructor
public class TurnEvent {

    /** 事件类型：文本增量（载荷为文本片段）。 */
    public static final String TYPE_DELTA = "delta";

    /** 事件类型：状态变更。 */
    public static final String TYPE_STATUS = "status";

    /** 事件类型：终态（载荷为终态详情 JSON）。 */
    public static final String TYPE_TERMINAL = "terminal";

    /** 事件类型：SSE 心跳保活（不占业务 seq、不落库，seq=0）。 */
    public static final String TYPE_HEARTBEAT = "heartbeat";

    /** 事件类型：混合意图分支开始（载荷含 tag/subtaskSeq）。 */
    public static final String TYPE_SUBTASK_STARTED = "subtask_started";

    /** 事件类型：混合意图分支结束（载荷含 tag/status/answer）。 */
    public static final String TYPE_SUBTASK_FINISHED = "subtask_finished";

    /** 事件类型：混合意图最终汇总答案。 */
    public static final String TYPE_FINAL = "final";

    /** 轮次 ID。 */
    private Long turnId;

    /** 轮内单调递增序号（Redis INCR），断线续读的游标。 */
    private Long seq;

    /** 事件类型：delta / status / terminal / heartbeat。 */
    private String type;

    /** 事件载荷 JSON：delta 为文本片段，terminal 为终态详情。 */
    private String payload;
}
