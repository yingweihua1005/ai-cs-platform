package com.ai.common;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 两仓独立编译的 AICS-EVAL/1 字节契约。禁止解析后重新序列化再验签。
 * @author ai-cs-platform
 */
public final class EvaluationWire {
    private static final int MIN_KEY_BYTES = 32;
    private static final String DOMAIN_SEPARATOR = ":";
    public static final String PROTOCOL = "AICS-EVAL/1";

    /** 工具类无实例状态。 */
    private EvaluationWire() { }

    /**
     * 原文摘要不剔除空白，也不改变换行符。
     * @param raw 原始字符串
     * @return 小写 SHA-256
     */
    public static String digest(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * 每帧前置四字节大端长度，清单和回执使用不同域。
     * @param kind manifest 或 receipt
     * @param id 密钥代号
     * @param raw 签名原文
     * @param key Base64 编码的独立密钥
     * @return 十六进制认证码
     */
    public static String sign(String kind, String id, String raw, String key) {
        byte[] decoded = Base64.getDecoder().decode(key);
        if (decoded.length < MIN_KEY_BYTES) {
            throw new IllegalArgumentException("评测签名密钥过短");
        }
        try {
            Mac signer = Mac.getInstance("HmacSHA256");
            signer.init(new SecretKeySpec(decoded, "HmacSHA256"));
            for (String part : new String[]{PROTOCOL + DOMAIN_SEPARATOR + kind, id, raw}) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                signer.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                signer.update(bytes);
            }
            return HexFormat.of().formatHex(signer.doFinal());
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * 凭证或认证码缺失时拒绝，比较 UTF-8 字节。
     * @param expected 服务端期望值
     * @param actual 对端提交值
     * @return 是否一致
     */
    public static boolean matches(String expected, String actual) {
        return expected != null && !expected.isBlank() && actual != null
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
