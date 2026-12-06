package com.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 提交轮次的立即响应（tasks 2.4「提交立即返回」场景）。
 *
 * <p>提交后模型尚未开始执行，响应只含 turnId / sessionId / 初始状态；
 * 调用方凭 turnId 订阅 SSE 拿增量与终态。
 *
 * @author ai-cs-platform
 */
@Data
@AllArgsConstructor
public class TurnSubmitResponse {

    /** 轮次 ID。 */
    private Long turnId;

    /** 会话 ID（首轮新建时返回新生成的）。 */
    private Long sessionId;

    /** 初始状态：PENDING（等待执行）。 */
    private String status;
}
