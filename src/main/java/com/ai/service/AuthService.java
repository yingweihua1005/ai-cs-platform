package com.ai.service;

/**
 * 认证服务接口：内部账号登录、凭证签发/校验/注销。
 *
 * <p><b>分层规范</b>：AuthFilter 与 AuthController 只依赖本接口；口令比对、
 * BCrypt、Redis 凭证读写全部在 {@link com.ai.service.impl.AuthServiceImpl}。
 *
 * @author ai-cs-platform
 */
public interface AuthService {

    /**
     * 登录：校验账号口令，成功签发凭证。
     *
     * <p>口令错误与用户不存在走同一分支返回 UNAUTHORIZED，避免账号枚举攻击。
     *
     * @param tenantId 租户 ID
     * @param username 账号名
     * @param password 明文口令
     * @return 签发的凭证
     */
    String login(Long tenantId, String username, String password);

    /**
     * 校验凭证并解析身份。
     *
     * @param token 凭证
     * @return 身份快照（tenantId + userId），凭证无效或过期返回 null
     */
    Identity resolve(String token);

    /**
     * 注销：删除 Redis 凭证，所有实例立即失效。
     *
     * @param token 凭证
     */
    void logout(String token);

    /** 供过滤器使用的不可变身份快照，与 TenantContext.Identity 字段对齐。 */
    record Identity(Long tenantId, String userId) {
    }
}
