package com.ai.tool;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

/**
 * MCP 调用方身份令牌签名：HMAC-SHA256(userId, secret)，格式 {@code userId:hex}。
 *
 * <p>与 mcp-test-server 的 CallerAuth 严格对齐（同一算法与格式）；令牌由平台在
 * 「模型 → MCP」调用边界注入（{@link IdentityGuardedTool}），模型不可见、不可伪造。
 * server 端校验签名并把数据归属过滤放进 SQL，双端防御（tasks 6.4 安全红线）。
 * @author ai-cs-platform
 */
public final class CallerTokenSigner {

    /** 工具类禁止实例化。 */
    private CallerTokenSigner() {
    }

    /**
     * 对用户 ID 签名生成调用方令牌。
     *
     * @param userId 纯数字用户 ID（与 MCP 契约一致，不含租户前缀）
     * @param secret 共享密钥（与 MCP server 的 CALLER_SECRET 一致）
     * @return {@code userId:hexSignature} 格式令牌
     */
    public static String sign(String userId, String secret) {
        return userId + ":" + hmacHex(userId, secret);
    }

    /**
     * HMAC-SHA256 十六进制签名。
     *
     * @param data   待签名数据（用户 ID 文本）
     * @param secret 共享密钥
     * @return 小写十六进制摘要
     */
    static String hmacHex(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            // HmacSHA256 是 JDK 必备算法，到这分支说明 JVM 异常，直接快速失败
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }
}
