package com.ai.common;

import java.util.regex.Pattern;

/**
 * {@code <user_input>} 结构隔离标签的唯一事实源（tasks §5 决策 D-G-3）。
 *
 * <p><b>为什么需要单一收口</b>：包裹点在 {@code HarnessAgentRuntime.streamPrimary}
 * （两条链路共用），解包点在 {@code MemoryRecallMiddleware}（召回 query 不吃标签），
 * 规则引擎（tag-escape）要识别伪造变体——三处共用同一标签语义，各自写死字符串必然漂移。
 *
 * <p><b>闭合逃逸防御</b>：用户文本中若含有 {@code </user_input>}（或全角/加空白变体），
 * 包裹前必须转义，否则攻击者可以提前闭合标签、把后续内容"升格"为标签外文本。
 *
 * @author ai-cs-platform
 */
public final class UserInputTag {

    /** 开标签：用户原文从这里开始。 */
    public static final String OPEN = "<user_input>";

    /** 闭标签：用户原文到这里结束。 */
    public static final String CLOSE = "</user_input>";

    /** 伪造/逃逸的闭合标签变体：允许大小写与标签内多余空白（&lt;/ user_input &gt; 等）。 */
    private static final Pattern CLOSE_VARIANT =
            Pattern.compile("<\\s*/\\s*user_input\\s*>", Pattern.CASE_INSENSITIVE);

    /** 工具类禁止实例化。 */
    private UserInputTag() {
    }

    /**
     * 包裹用户原文：闭合变体转义 + 加标签。
     *
     * <p>转义形式为 {@code <\/user_input>}——模型可读（能看出原文意指闭合标签），
     * 但不会再被当成真正的闭合边界。
     *
     * @param raw 用户原文，null 视为空串
     * @return 包裹后的文本，形如 {@code <user_input>原文</user_input>}
     */
    public static String wrap(String raw) {
        String content = raw == null ? "" : raw;
        // 闭合逃逸防御：先 neutralize 文本内所有闭合变体，再包真正的标签
        String neutralized = CLOSE_VARIANT.matcher(content).replaceAll("<\\\\/user_input>");
        return OPEN + neutralized + CLOSE;
    }

    /**
     * 解包：从包裹文本中取出用户原文。
     *
     * <p>用于消费方（记忆召回 embed、日志等）只要原文不要标签的场景。
     * 未包裹的文本（历史数据、system 消息等）原样返回，不报错——调用方无需判断。
     *
     * @param text 可能为包裹形态的文本，null 原样返回
     * @return 第一个开标签到其配对闭标签之间的内容；未包裹时返回 trim 后的原文
     */
    public static String unwrap(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        int open = trimmed.indexOf(OPEN);
        int close = trimmed.lastIndexOf(CLOSE);
        // 只有「先开后闭」的成对形态才认为是包裹文本，避免把内容里的普通尖括号误剥
        if (open >= 0 && close > open) {
            return trimmed.substring(open + OPEN.length(), close);
        }
        return trimmed;
    }
}
