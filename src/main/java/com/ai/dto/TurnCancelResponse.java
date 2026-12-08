package com.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 取消轮次的响应（tasks 2.10）。
 *
 * <p>按用户拍板：cancel 端点<b>同步返回 202 + 当前状态</b>，真正的中断异步发生——
 * SDK 是协作式中断，要跑到下一个 checkpoint 才停，同步等待会超时。调用方凭 {@code turnId}
 * 订阅 SSE 拿 terminal(INTERRUPTED) 终态。
 *
 * <p>{@code accepted} 语义：true=取消信号已写入并广播（含幂等重复取消）；false 不使用，
 * 拒绝场景走业务异常（跨租户 404 / Redis 故障 503）。
 *
 * @author ai-cs-platform
 */
@Data
@AllArgsConstructor
public class TurnCancelResponse {

    /** 轮次 ID。 */
    private Long turnId;

    /** 当前状态：RUNNING/PENDING（已受理待中断）或某终态（幂等返回）。 */
    private String status;

    /** 取消信号是否已受理。 */
    private boolean accepted;
}
