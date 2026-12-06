package com.ai.service;

import com.ai.entity.Turn;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 轮次读路径服务接口：轮次终态查询 + SSE 事件流订阅（tasks 2.6 / 2.7 / 2.8）。
 *
 * <p><b>分层规范</b>：Controller 只依赖本接口；归属校验、DB 补漏、Redis 订阅等
 * 数据访问全部在 {@link com.ai.service.impl.TurnStreamServiceImpl}。
 *
 * @author ai-cs-platform
 */
public interface TurnStreamService {

    /**
     * 查询轮次终态（SSE 断线兜底）。跨租户一律 404，不泄漏资源存在性。
     *
     * @param turnId 轮次 ID
     * @return 轮次实体（含完整答案）
     */
    Turn getTurn(long turnId);

    /**
     * SSE 订阅轮次事件：先补漏再实时，终态关闭。
     *
     * @param turnId 轮次 ID
     * @param after  已收到的最大 seq，补漏只推其后的事件
     * @return SSE 发射器（由 Spring MVC 写回事件流）
     */
    SseEmitter subscribe(long turnId, long after);
}
