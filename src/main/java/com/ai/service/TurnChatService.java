package com.ai.service;

import com.ai.dto.TurnSubmitRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 合并式对话服务接口（Coze / Dify stream 风格，独立于分离式双接口方案）。
 *
 * <p><b>架构定位（2026-12-06 用户拍板）</b>：平台并存两条独立的对话入口链路——
 * <ul>
 *   <li><b>分离式</b>：{@code POST /api/turns} + {@code GET /api/turns/{id}/events}，
 *       异步执行 + turn_event 事实源 + Redis Pub/Sub + DB 补漏。服务于需要断线续读、
 *       多消费者、渠道回调（企微）的场景，实现见 {@code TurnService} / {@code TurnStreamService}；</li>
 *   <li><b>合并式（本接口）</b>：{@code POST /api/turns/stream} 一个请求完成提交 + 流式应答，
 *       执行与连接生命周期绑定，delta 直接写响应体。<b>不落 turn_event、不走 Redis 事件频道、
 *       无订阅、无补漏</b>——订阅动作不存在，竞态从结构上消除。服务于网页 / App 客户端。</li>
 * </ul>
 *
 * <p>两条链路<b>共享</b>的底座：HarnessAgentRuntime（同一智能体与会话记忆）、
 * turn 表（轮次实体与最终答案持久化）、限流、会话租约、幂等键、租户隔离。
 * <b>不共享</b>：事件基础设施（本链路刻意不使用）。两套实现互相独立、互不依赖，
 * 任何一侧的改动不影响另一侧。
 *
 * @author ai-cs-platform
 */
public interface TurnChatService {

    /**
     * 合并式对话：一次请求内完成「提交 + 绑连接流式执行」。
     *
     * <p>前置校验（限流 / 幂等 / 会话归属 / 租约 / 租户配额）在返回流之前同步完成，
     * 失败以 JSON 错误响应（与 Coze 一致：流开始前的错误走 HTTP 状态码）；
     * 校验通过后返回 SSE 流，delta 逐片直接写入本连接，终态关闭。
     *
     * <p>幂等语义：同一幂等键重复请求且原轮次已终态时，重放最终答案（单条 delta + terminal），
     * 不重复调用模型；原轮次未终态时返回 SESSION_BUSY。
     *
     * @param request 提交请求（消息内容 + 幂等键 + 可选会话 ID），与分离式同一契约
     * @return SSE 发射器（Spring MVC 写回事件流；客户端断开时执行继续并把答案落库）
     */
    SseEmitter chat(TurnSubmitRequest request);
}
