package com.ai.memory;

import io.agentscope.core.agent.RuntimeContext;

/**
 * 从 AgentScope {@link RuntimeContext} 解析出的调用者身份（M2 记忆工具越权防线）。
 *
 * <p>用户键在 {@code HarnessAgentRuntime.streamPrimary} 里被构造成 {@code tenantId:userId}
 * 复合形式（SDK 只按 (userId, sessionId) 隔离，跨租户可能撞号）；本类负责拆回两段。
 *
 * <p><b>fail-closed</b>：身份缺失或格式非法时直接抛异常，绝不返回默认租户/用户兜底——
 * 否则会造成跨租户写入/读取。这是安全红线。
 *
 * @param tenantId       租户 ID
 * @param userId         租户内用户 ID
 * @param sessionId      会话 ID（字符串原值）
 * @param sessionIdAsLong 会话 ID 的数值形式；非法时返回 null（仅用于审计溯源，不影响隔离）
 * @author ai-cs-platform
 */
public record ToolIdentity(long tenantId, String userId, String sessionId, Long sessionIdAsLong) {

    /** RuntimeContext.userId 的复合格式分隔符：tenant:user。 */
    private static final char IDENTITY_SEPARATOR = ':';

    /** 从 RuntimeContext 解析身份；缺失即抛异常（fail-closed）。 */
    public static ToolIdentity from(RuntimeContext ctx) {
        if (ctx == null) {
            throw new IllegalStateException("无 RuntimeContext，拒绝执行记忆工具（身份缺失）");
        }
        String userKey = ctx.getUserId();
        if (userKey == null || userKey.indexOf(IDENTITY_SEPARATOR) < 0) {
            throw new IllegalStateException("RuntimeContext.userId 非 tenant:user 复合格式，拒绝执行记忆工具");
        }
        int sep = userKey.indexOf(IDENTITY_SEPARATOR);
        long tenantId;
        try {
            tenantId = Long.parseLong(userKey.substring(0, sep));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("RuntimeContext.userId 租户段非法：" + userKey, e);
        }
        String userId = userKey.substring(sep + 1);
        if (userId.isBlank()) {
            throw new IllegalStateException("RuntimeContext.userId 用户段为空，拒绝执行记忆工具");
        }
        String sessionId = ctx.getSessionId();
        Long sessionIdAsLong = null;
        if (sessionId != null) {
            try {
                sessionIdAsLong = Long.parseLong(sessionId);
            } catch (NumberFormatException ignored) {
                // 会话 ID 非数字（如 SDK 默认 agent 名）：不影响身份隔离，仅审计溯源留空
            }
        }
        return new ToolIdentity(tenantId, userId, sessionId, sessionIdAsLong);
    }
}
