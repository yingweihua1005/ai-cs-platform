package com.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 登录成功响应 DTO：返回凭证与租户 ID，供前端后续请求携带。
 *
 * <p>不返回口令哈希或任何敏感字段。userId 不在此返回——前端不需要知道内部 user_id，
 * 它由后端从凭证解析，前端伪造无效（身份不可篡改）。
 *
 * @author ai-cs-platform
 */
@Data
@AllArgsConstructor
public class LoginResponse {

    /** Bearer 凭证。 */
    @lombok.ToString.Exclude
    private String token;

    /** 租户 ID，便于前端展示/校验。 */
    private Long tenantId;
}
