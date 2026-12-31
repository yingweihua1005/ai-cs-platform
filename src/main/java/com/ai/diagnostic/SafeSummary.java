package com.ai.diagnostic;

import com.ai.common.PiiPatterns;
import java.util.regex.Pattern;

/**
 * 诊断展示文本唯一入口。结构化载荷由调用方逐字段投影，不接受拼接后的原始报文。
 * @author ai-cs-platform
 */
public final class SafeSummary {
    private static final String IDENTIFIER = "[a-zA-Z0-9_.:-]{1,96}";
    private static final int MAX_SCAN = 8192;
    private static final int MAX_TEXT = 512;
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)authorization|signature|cookie|caller[_-]?token|access[_-]?token|private[_-]?key|bearer\\s|password|secret|token[\\s\"']*[:=]|api[_ -]?key|签名|密钥|密码|地址|住址|"
            + "kbsec-|sk-[a-z0-9]|[{}<>]|@|https?://|[a-zA-Z0-9_/-]{32,}");
    private static final Pattern NUMBER = Pattern.compile("\\d{7,}");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}]");

    private SafeSummary() {
    }

    /** 仅放行平台自有的分支序号，兼容专员任务号中的 sk- 字符组合。 */
    public static String branch(String value) {
        return value != null && value.matches("task-[0-9]{1,4}") ? value : of(value);
    }

    /** 证据定位键不接受任意文本、凭证前缀或可识别的个人信息。 */
    public static String identifier(String id) {
        if (id == null || !id.matches(IDENTIFIER)
                || NUMBER.matcher(id).find()
                || id.matches("(?i).*(kbsec-|sk-|api[_-]?key|password|secret|token).*")) {
            return null;
        }
        return PiiPatterns.mask(id).equals(id) ? id : null;
    }

    /** 超长先限制扫描预算，命中凭证或结构片段时整段省略，避免截出半个密钥。 */
    public static String of(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        if (text.length() > MAX_SCAN || SENSITIVE.matcher(text).find()) {
            return "已隐藏敏感或复杂内容";
        }
        String masked = NUMBER.matcher(PiiPatterns.mask(text)).replaceAll("***");
        masked = CONTROL.matcher(masked).replaceAll(" ");
        if (masked.length() <= MAX_TEXT) {
            return masked;
        }
        int end = MAX_TEXT - 1;
        if (Character.isHighSurrogate(masked.charAt(end - 1))) {
            end--;
        }
        return masked.substring(0, end) + "…";
    }
}
