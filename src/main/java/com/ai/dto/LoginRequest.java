package com.ai.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 登录请求 DTO。
 *
 * <p>只含认证所需三要素。注意：租户与账号由本 DTO 提供用于<b>校验凭证</b>，
 * 一旦登录成功，后续业务身份一律从 {@code TenantContext}（由凭证解析）读取，
 * 请求体中的身份字段永远不会被信任（tasks 1.5 / web-console 身份不可篡改场景）。
 *
 * @author ai-cs-platform
 */
@Data
public class LoginRequest {

    /** 租户 ID。 */
    @NotNull(message = "租户 ID 不能为空")
    private Long tenantId;

    /** 登录账号。 */
    @NotBlank(message = "账号不能为空")
    @lombok.ToString.Exclude
    private String username;

    /** 明文口令，仅用于与 BCrypt 哈希比对，不落库、不进日志。 */
    @NotBlank(message = "口令不能为空")
    @lombok.ToString.Exclude
    private String password;
}
