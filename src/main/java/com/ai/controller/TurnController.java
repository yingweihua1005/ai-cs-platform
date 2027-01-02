package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.TurnCancelResponse;
import com.ai.dto.TurnSubmitRequest;
import com.ai.dto.TurnSubmitResponse;
import com.ai.dto.TurnView;
import com.ai.service.TurnCancelService;
import com.ai.service.TurnChatService;
import com.ai.service.TurnService;
import com.ai.service.TurnStreamService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 轮次 HTTP 入口：提交提问 + SSE 订阅事件 + 轮次查询（tasks 2.1 / 2.6）。
 *
 * <p><b>分层边界</b>（CONSTITUTION §7.1）：本类只做协议转换——解析 HTTP 输入、
 * 委托 service、组装 HTTP 响应；**不得**注入 repository / mapper / RedisTemplate，
 * 数据访问一律在 service 层。业务逻辑归属：提交/执行在 {@link TurnService}，
 * 轮次读路径（终态查询 + SSE 事件流）在 {@link TurnStreamService}。
 *
 * @author ai-cs-platform
 */
@RestController
@RequestMapping("/api/turns")
@RequiredArgsConstructor
public class TurnController {

    private final TurnService turnService;
    private final TurnStreamService turnStreamService;
    private final TurnChatService turnChatService;
    private final TurnCancelService turnCancelService;

    /**
     * 提交提问。身份由过滤器注入 TenantContext，不读请求体身份。
     */
    @PostMapping
    public ResponseEntity<ApiResponse<TurnSubmitResponse>> submit(
            @Valid @RequestBody TurnSubmitRequest request) {
        return ResponseEntity.ok(ApiResponse.success(turnService.submit(request)));
    }

    /**
     * 合并式提交：一个请求完成「提交 + 流式应答」（Coze / Dify / LangGraph stream 风格）。
     *
     * <p>请求体与 {@link #submit(TurnSubmitRequest)} 完全一致。走<b>独立的合并式链路</b>
     * （{@link TurnChatService}，2026-12-06 用户拍板与分离式分开实现）：执行与连接生命周期
     * 绑定，delta 直接写入本响应——不使用 turn_event / Redis 事件 / DB 补漏那套分离式基础设施。
     * 与分离式共享同一智能体与会话记忆、turn 表、限流、租约、幂等键。
     *
     * <p>两条链路并存可随时切换：本端点给网页 / App；分离式双接口（submit + events）保持
     * 原样不动，继续服务于断线续读与渠道回调（企微）场景。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@Valid @RequestBody TurnSubmitRequest request) {
        return turnChatService.chat(request);
    }

    /**
     * 查询轮次终态（SSE 断线兜底）。归属校验在 service 层，跨租户一律 404。
     * 返回 {@link TurnView} 只读视图（tasks 0.12：entity 不出 service 层）。
     */
    @GetMapping("/{turnId}")
    public ResponseEntity<ApiResponse<TurnView>> getTurn(@PathVariable Long turnId) {
        return ResponseEntity.ok(ApiResponse.success(turnStreamService.getTurn(turnId)));
    }

    /**
     * 取消正在执行的轮次（tasks 2.10）。
     *
     * <p>同步返回 202 + 当前状态：SDK 是协作式中断，要跑到下一个 checkpoint 才真正停下，
     * 同步等待会超时。调用方凭 turnId 订阅 SSE 拿 terminal(status=INTERRUPTED) 终态。
     * 归属校验与跨租户 404 在 service 层，身份取 TenantContext 不信任请求体。
     */
    @PostMapping("/{turnId}/cancel")
    public ResponseEntity<ApiResponse<TurnCancelResponse>> cancel(@PathVariable Long turnId) {
        return ResponseEntity.status(202).body(ApiResponse.success(turnCancelService.requestCancel(turnId)));
    }

    /**
     * SSE 订阅轮次事件：先补漏（DB 中 after 之后已落库事件）再实时（Redis Pub/Sub），
     * seq 去重，终态关闭。流程细节见 {@link TurnStreamService#subscribe(long, long)}。
     */
    @GetMapping(value = "/{turnId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable Long turnId,
                             @RequestParam(defaultValue = "0") long after) {
        return turnStreamService.subscribe(turnId, after);
    }

    /**
     * 按修订号保存本人对成功回答的评价，重复内容保持幂等。
     * @param id 来源轮次
     * @param stars 用户主动选择的一至五星
     * @param solved 是否解决
     * @param version 修改前的版本
     * @return 保存后的轮次和最新反馈
     * @throws com.ai.common.BizException 轮次不可用、输入错误或并发修改
     */
    @PostMapping("/{id}/feedback")
    public ResponseEntity<ApiResponse<TurnView>> feedback(@PathVariable long id, @RequestParam int stars,
            @RequestParam boolean solved, @RequestParam long version) {
        return ResponseEntity.ok(ApiResponse.success(turnStreamService.feedback(id, stars, solved, version)));
    }

}
