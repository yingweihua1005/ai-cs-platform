package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.LoginRequest;
import com.ai.dto.LoginResponse;
import com.ai.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证入口：仅提供登录（注销由业务侧在需要时调用）。
 *
 * <p>本端点是公开路径（见 AuthFilter.PUBLIC_PATHS），无需凭证即可访问。
 * 登录成功后签发凭证，返回给调用方；后续所有受保护端点凭该凭证访问。
 *
 * <p>身份不可篡改：登录请求体里的 tenantId/username 只用于校验，
 * 成功后身份由凭证唯一确定，业务侧不读请求体身份（tasks 1.5）。
 *
 * @author ai-cs-platform
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    /**
     * 登录：校验 tenantId + username + password，成功返回凭证。
     *
     * @param request 登录请求（已通过 Bean Validation）
     * @return 统一响应体，data 为凭证
     */
    @PostMapping("/login")
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        String token = authService.login(request.getTenantId(), request.getUsername(), request.getPassword());
        return ApiResponse.success(new LoginResponse(token, request.getTenantId()));
    }
}
