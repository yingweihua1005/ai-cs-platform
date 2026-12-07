package com.ai.tool;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CallerTokenSigner 单测：签名格式与 HMAC-SHA256 算法正确性。
 *
 * <p>与 mcp-test-server 的 CallerAuth 严格对齐（同一算法/格式），此处用独立实现
 * 的参考算法交叉验证——两边任何一侧改算法都会在此测试暴露。
 */
class CallerTokenSignerTest {

    /** 参考密钥（测试值，非生产密钥）。 */
    private static final String SECRET = "unit-test-secret";

    @Test
    void signShouldProduceUserIdColonHexFormat() {
        String token = CallerTokenSigner.sign("1", SECRET);
        // 格式契约：userId:hexSignature
        assertEquals("1:", token.substring(0, 2));
        assertTrue(token.length() > 2, "签名部分不能为空");
    }

    @Test
    void signShouldMatchIndependentHmacImplementation() throws Exception {
        // 独立实现 HMAC-SHA256，交叉验证签名值
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal("1".getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            hex.append(String.format("%02x", b));
        }
        assertEquals("1:" + hex, CallerTokenSigner.sign("1", SECRET));
    }

    @Test
    void differentSecretsShouldProduceDifferentSignatures() {
        // 密钥不同签名必然不同：防止「任意密钥都能过」的实现错误
        assertNotEquals(CallerTokenSigner.sign("1", SECRET),
                CallerTokenSigner.sign("1", SECRET + "-x"));
    }

    @Test
    void differentUserIdsShouldProduceDifferentSignatures() {
        // 用户不同签名不同：防止「签名与用户无关」的实现错误
        assertNotEquals(CallerTokenSigner.sign("1", SECRET),
                CallerTokenSigner.sign("2", SECRET));
    }
}
