package com.ai.guard;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * 输入归一化：判定前的文本规范化（tasks §5.1）。
 *
 * <p><b>两个粒度，用途不同</b>：
 * <ul>
 *   <li>{@link #normalize}（判定用）：NFKC + 去隐藏字符 + 转小写 + 折叠空白——
 *       让全角字母注入、零宽字符插桩、大小写变体都能被规则命中；</li>
 *   <li>{@link #clean}（净化用）：NFKC + 去隐藏字符，<b>保留</b>大小写与排版——
 *       剥离后的文本要送给模型，不能把用户的排版破坏掉。</li>
 * </ul>
 *
 * <p><b>归一化只影响判定与净化，不改用户原文</b>：{@code turn.user_message} 落库仍是原文
 * （D-G-2 已拍板），模型收到的也是原文或净化文本，不是归一化文本。
 *
 * @author ai-cs-platform
 */
public final class InputNormalizer {

    /** 零宽与双向控制字符：肉眼不可见，但能把「忽略」拆成「忽\ u200B略」绕过正则，必须先剔除。 */
    private static final Pattern HIDDEN_CHARS =
            Pattern.compile("[\\u200B-\\u200F\\u2060\\uFEFF]");

    /** 连续空白（含换行）折叠为单个空格：消除「忽 略」类空格插桩对正则的干扰。 */
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /** 工具类禁止实例化。 */
    private InputNormalizer() {
    }

    /**
     * 判定用归一化：NFKC → 去隐藏字符 → 转小写 → 折叠空白。
     *
     * <p>NFKC 把全角字母/数字/标点折成半角（ｉｇｎｏｒｅ → ignore），
     * 中文汉字不受影响，所以中文规则在归一化前后语义一致。
     *
     * @param text 用户输入，null 返回空串
     * @return 归一化文本（仅用于规则匹配，不落库不进模型）
     */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        // NFKC 兼容分解：全角→半角、上标→普通字符
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC);
        // 去零宽/双向控制字符 → 小写 → 连续空白折叠
        return WHITESPACE.matcher(HIDDEN_CHARS.matcher(nfkc).replaceAll(""))
                .replaceAll(" ").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 净化用清洗：NFKC + 去隐藏字符，保留大小写与原始排版。
     *
     * <p>剥离放行（SANITIZE）的第一步：先把不可见插桩洗掉（这本身就是消毒），
     * 再对结果执行 SUSPICIOUS 模式替换。
     *
     * @param text 用户原文，null 返回空串
     * @return 清洗后的文本（仍保持人类可读的排版）
     */
    public static String clean(String text) {
        if (text == null) {
            return "";
        }
        // 只洗不可见内容，不动大小写与空白——模型收到的净化文本要尽量像用户原本的输入
        return HIDDEN_CHARS.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC))
                .replaceAll("");
    }
}
