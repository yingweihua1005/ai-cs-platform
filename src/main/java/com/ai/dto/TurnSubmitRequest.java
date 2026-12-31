package com.ai.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 提交轮次请求（tasks 2.1）。
 *
 * <p><b>身份不来自本请求</b>：tenantId / userId 由认证过滤器从凭证解析并注入 TenantContext，
 * 请求体里带身份字段是多余的、且会被忽略——客户端伪造身份无效（tenant-auth spec）。
 * 本 DTO 只含业务输入：会话、问题、幂等键。
 *
 * <p>sessionId 为 null 时由服务端新建会话（首轮提问）；非 null 时必须校验归属，
 * 防止跨会话越权（404 而非 403，避免泄漏资源存在性）。
 *
 * @author ai-cs-platform
 */
@Data
public class TurnSubmitRequest {

    /** 会话 ID；为空表示新建会话。 */
    private Long sessionId;

    /** 客户端实际接收到的追问轮次，必须与同会话紧邻待补匹配，不能作为身份凭据。 */
    @jakarta.validation.constraints.Positive
    private Long replyToTurnId;

    /** 用户原始提问。长度上限由校验注解约束，超长输入在进入模型前被拒。 */
    @NotBlank(message = "提问内容不能为空")
    @lombok.ToString.Exclude
    private String message;

    /** 客户端幂等键：网络重试携带相同键 MUST 返回同一 turnId，不重复执行模型。 */
    @NotBlank(message = "幂等键不能为空")
    @lombok.ToString.Exclude
    private String idempotencyKey;
}
