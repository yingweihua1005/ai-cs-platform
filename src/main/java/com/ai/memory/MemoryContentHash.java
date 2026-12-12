package com.ai.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 长期记忆内容哈希（2026-12-12 合规删除 tombstone 的单一事实源）。
 *
 * <p><b>为什么带租户与用户段</b>：哈希覆盖 {@code tenantId:userId:content}，使相同内容在
 * 不同租户/用户下哈希完全不同——避免 A 用户删掉的内容误伤 B 用户写入相同文本。
 *
 * <p><b>为什么用 sha256 而非原文比对</b>：tombstone 表只存定长哈希，不存记忆正文（隐私要求：
 * 删除审计不留原文副本）；1024 字的内容压成 64 位十六进制，索引高效。
 *
 * <p>纯静态工具，无状态，可安全并发；哈希失败（JDK 无 SHA-256，理论不可能）以
 * IllegalStateException 抛出，fail-closed 拒写而非放行。
 *
 * @author ai-cs-platform
 */
public final class MemoryContentHash {

    /** 哈希算法：JDK 必带，输出 64 位十六进制。 */
    private static final String ALGORITHM = "SHA-256";

    /** 分隔符：与哈希绑定的身份段拼接，避免歧义（内容本身也可能含冒号）。 */
    private static final String SEP = ":";

    /**
     * 计算 tombstone 键：sha256(tenantId:userId:content.trim())。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @param content  记忆内容（内部 trim，与写路径 entity.setContent(content.trim()) 对齐）
     * @return 64 位小写十六进制哈希
     */
    public static String hash(long tenantId, String userId, String content) {
        String normalized = tenantId + SEP + userId + SEP + (content == null ? "" : content.trim());
        try {
            byte[] digest = MessageDigest.getInstance(ALGORITHM)
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // JDK 规范保证 SHA-256 可用；真发生即 fail-closed，绝不降级成"不比对墓碑"
            throw new IllegalStateException("SHA-256 不可用，无法计算记忆墓碑哈希", e);
        }
    }

    private MemoryContentHash() {
        // 工具类禁止实例化
    }
}
