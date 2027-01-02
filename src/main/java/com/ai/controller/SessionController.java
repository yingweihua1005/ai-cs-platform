package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.common.TenantContext;
import com.ai.dto.SessionHistory;
import com.ai.service.SessionDistillationService;
import com.ai.service.SessionHistoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话 HTTP 入口：本人历史查询与显式关闭。
 *
 * <p><b>分层边界</b>（CONSTITUTION §7.1）：本类只做协议转换——身份从登录态 TenantContext 取，
 * 不读请求体/路径里的身份字段（防越权）；数据访问一律委托 service，不注入 repository/mapper。
 *
 * <p>关闭只置 CLOSED + closed_at，**不直接蒸馏**——蒸馏由异步任务统一消费，
 * 保证触发与计算解耦、多实例安全（D-M3-1）。
 *
 * @author ai-cs-platform
 */
@RestController
@RequestMapping("/api/session")
@RequiredArgsConstructor
public class SessionController {

    private final SessionDistillationService distillationService;
    private final SessionHistoryService historyService;

    /**
     * 只读幂等，个人历史禁止中间代理或浏览器缓存。
     * @param page 从 1 开始的页码
     * @return 本人会话页，失败统一走全局异常处理
     */
    @GetMapping
    public ResponseEntity<ApiResponse<SessionHistory.Page<SessionHistory.Summary>>> sessions(@RequestParam(defaultValue = "1") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(historyService.sessions(page)));
    }

    /**
     * @param sessionId 会话编号
     * @param before 可选的排他轮次上界
     * @return 本人会话历史，跨主体与缺失均为 404
     */
    @GetMapping("/{sessionId}/turns")
    public ResponseEntity<ApiResponse<SessionHistory.History>> history(
            @PathVariable long sessionId, @RequestParam(required = false) Long before) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(historyService.history(sessionId, before)));
    }

    /**
     * 显式关闭会话（前端「新会话」按钮点击时调用）。重复关闭幂等，返回 false 不报错。
     */
    @PostMapping("/{sessionId}/close")
    public ResponseEntity<ApiResponse<Boolean>> close(@PathVariable long sessionId) {
        TenantContext.Identity identity = TenantContext.current();
        boolean closed = distillationService.closeSession(
                sessionId, identity.getTenantId(), identity.getUserId());
        return ResponseEntity.ok(ApiResponse.success(closed));
    }

    /**
     * 按时间读取当前账号的反馈，包含较早会话的延迟反馈。
     * @param since 起始时间，Unix 毫秒
     * @param page 一起始页号
     * @return 本人的反馈页
     */
    @GetMapping("/feedback")
    public ResponseEntity<ApiResponse<SessionHistory.Page<SessionHistory.Feedback>>> feedback(
            @RequestParam long since, @RequestParam int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(historyService.feedback(since, page)));
    }

}
