package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.common.TenantContext;
import com.ai.service.SessionDistillationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话生命周期 HTTP 入口（M3）：显式关闭 API。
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
}
