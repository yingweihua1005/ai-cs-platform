package com.ai.agent.intent;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 纯寒暄规则短路（R3 intent-routing 2.5，design §4.4）。
 *
 * <p>动机（旧平台 2026-11-15 实测证据，{@code ChitchatShortcutter} 同源）：
 * 通用寒暄轮的模型耗时 2.4~3.4s，其中 prompt prefill 与网络占大头；寒暄答复无需任何
 * 上下文推理，每轮固定烧一次 LLM 调用纯属浪费。短路后整轮 &lt;100ms、零 token 成本。
 *
 * <p>匹配方式：先归一化（小写 + 去掉全部空白与常见标点），剩余文本必须是白名单 token
 * 的 1~N 次拼接——「再见，拜拜」「谢谢谢谢」能命中，而「你好，帮我查订单」
 * （含非白名单片段）与「你好世界」不会命中。
 *
 * <p><b>安全线（spec「寒暄短路安全线」）</b>——本类只负责白名单匹配这一道，
 * 完整四条件（仅 GENERAL、无槽位、无订单号、无上下文号）由调用方（意图编排服务）合成：
 * <ul>
 *   <li>归一化后必须完全由白名单 token 组成，带任何诉求的句子不命中；</li>
 *   <li>仅问候/致谢/告别三类——「好的」「嗯」这类衔接词不短路，避免打断澄清/确认流程；</li>
 *   <li>调用侧先验安全线（标签与槽位），本类再验白名单，两层缺一不可。</li>
 * </ul>
 *
 * <p>「到哪了」这类极短句不会命中白名单（非寒暄 token），旧平台踩过的
 * 「极短句误短路」坑（AgentTurnRunner.java:346-355 注释）在结构上不可能复现。
 * @author ai-cs-platform
 */
public final class ChitchatShortcutter {

    private ChitchatShortcutter() {
    }

    /** 归一化时剔除的字符：空白与中英文常用标点（含句内分隔符）。 */
    private static final String STRIPPED = "[\\s!！?？.。,，、;；:：'\"“”‘’~～·…-]+";

    /** 寒暄文本长度上限（归一化后）：超过必含白名单外内容，直接不命中。 */
    private static final int MAX_CHITCHAT_LEN = 12;

    /** 问候类白名单（判定与取答复共用同一份归一化口径）。 */
    private static final List<String> GREETING_TOKENS = List.of(
            "你好", "您好", "你好呀", "您好呀", "哈喽", "哈罗", "嗨", "嗨嗨",
            "hi", "hello", "hey", "在吗", "在么", "在不在", "有人吗",
            "早安", "早上好", "上午好", "中午好", "下午好", "晚上好", "晚安");

    /** 致谢类白名单。 */
    private static final List<String> THANKS_TOKENS = List.of(
            "谢谢", "谢谢啦", "谢谢您", "谢谢你", "多谢", "多谢啦", "感谢", "感谢感谢",
            "辛苦了", "辛苦啦", "thx", "thks", "thanks", "thankyou");

    /** 告别类白名单。 */
    private static final List<String> FAREWELL_TOKENS = List.of(
            "再见", "拜拜", "回见", "下次再聊", "先这样", "就先这样",
            "bye", "byebye", "goodbye", "seeyou");

    /** token 拼接正则：单 token 或多 token 的组合都命中（「再见，拜拜」归一化后=再见+拜拜）。 */
    private static final Pattern GREETING = compile(GREETING_TOKENS);
    private static final Pattern THANKS = compile(THANKS_TOKENS);
    private static final Pattern FAREWELL = compile(FAREWELL_TOKENS);

    /**
     * 寒暄类别：短路时写入诊断与指标的可观测字段。
     */
    public enum Kind {
        /** 问候（你好/在吗/早上好…）。 */
        GREETING,
        /** 致谢（谢谢/辛苦了…）。 */
        THANKS,
        /** 告别（再见/拜拜…）。 */
        FAREWELL
    }

    /**
     * 判断整句是否命中寒暄白名单（判定与取答复用同一个归一化结果，避免口径漂移）。
     *
     * @param message 用户消息
     * @return true 表示纯寒暄句（可短路前提之一，还需安全线四条件全部满足）
     */
    public static boolean matches(String message) {
        return kind(normalize(message)) != null;
    }

    /**
     * 命中的寒暄类别（供指标打 tag 与诊断记录）。
     *
     * @param message 用户消息
     * @return greeting / thanks / farewell；未命中返回 null
     */
    public static String kindOf(String message) {
        Kind k = kind(normalize(message));
        return k == null ? null : k.name().toLowerCase();
    }

    /**
     * 取短路模板答复：按归一化文本 hash 在类别话术池中选变体，确定性（同句同答）。
     *
     * @param message 用户消息（必须先经 {@link #matches} 确认命中，否则抛异常暴露调用错误）
     * @return 模板话术
     */
    public static String replyFor(String message) {
        String norm = normalize(message);
        Kind kind = kind(norm);
        if (kind == null) {
            // 非寒暄句调本方法 = 调用方漏了 matches 判定，直接暴露编程错误
            throw new IllegalArgumentException("非寒暄句，不应调用 replyFor: " + message);
        }
        List<String> pool = switch (kind) {
            case GREETING -> List.of(
                    "您好！请问有什么可以帮您？",
                    "您好，很高兴为您服务。请描述您的问题～");
            case THANKS -> List.of(
                    "不客气，很高兴帮到您！如还有其他问题，随时找我。",
                    "不客气～后续有任何疑问，欢迎随时咨询。");
            case FAREWELL -> List.of(
                    "好的，感谢您的咨询，再见！如后续还有问题，欢迎随时回来。",
                    "再见，祝您生活愉快！");
        };
        return pool.get(Math.floorMod(norm.hashCode(), pool.size()));
    }

    /**
     * 判定归一化文本的寒暄类别。
     *
     * <p>长度上限 12（归一化后）：超过必含白名单外内容，直接不命中。
     *
     * @param norm 归一化文本
     * @return 类别；非寒暄返回 null
     */
    private static Kind kind(String norm) {
        if (norm.isEmpty() || norm.length() > MAX_CHITCHAT_LEN) {
            return null;
        }
        if (GREETING.matcher(norm).matches()) {
            return Kind.GREETING;
        }
        if (THANKS.matcher(norm).matches()) {
            return Kind.THANKS;
        }
        if (FAREWELL.matcher(norm).matches()) {
            return Kind.FAREWELL;
        }
        return null;
    }

    /**
     * 归一化：去首尾空白、小写、剔除全部空白与标点。
     *
     * @param message 原始消息
     * @return 归一化文本
     */
    private static String normalize(String message) {
        if (message == null) {
            return "";
        }
        return message.strip().toLowerCase().replaceAll(STRIPPED, "");
    }

    /**
     * 编译白名单 token 拼接正则。
     *
     * @param tokens 白名单 token 列表
     * @return ^(token1|token2|...)+$ 形态的正则
     */
    private static Pattern compile(List<String> tokens) {
        return Pattern.compile("^(?:" + String.join("|", tokens) + ")+$");
    }
}
