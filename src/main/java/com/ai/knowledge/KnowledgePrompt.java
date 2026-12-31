package com.ai.knowledge;

/**
 * 知识检索的系统提示词约定段（R2）。
 *
 * <p>主 Agent 仅在启用知识工具时追加此段，避免提示调用未注册的工具。
 *
 * <p><b>措辞纪律</b>：本段与 {@link KnowledgeTools} 的 {@code @Tool(description=...)} 是
 * 互补的两条提示——工具描述回答「这个工具是什么、返回什么」，本段回答「什么时候必须用它、
 * 拿到结果后怎么用」。两者不重复，改动时需同步检查是否出现矛盾表述。
 *
 * @author ai-cs-platform
 */
public final class KnowledgePrompt {

    /**
     * 知识检索使用约定段（追加在基础 sysPrompt 之后）。
     *
     * <p>关键约束三条：① 政策类问题必须先检索再作答（不凭记忆）；② 作答须标注 [n] 引用编号；
     * ③ {@code decision=ESCALATE} 时不得编造、须如实告知——这一条是防幻觉的核心，
     * 与 {@link KnowledgeUnavailableException} 的「不可用 ≠ 无命中」共同构成两道防线。
     */
    public static final String SEGMENT = "\n\n【知识检索使用约定】"
            + "涉及平台政策、流程、规则类问题（如退货政策、退款时效、售后规则、办理流程）时，"
            + "每轮必须先调用 search_knowledge 拿到本轮依据再作答。即使用户重复同一问题，也须重新检索，不能复用历史答复、引用编号或历史回执。"
            + "调用时必须同时提交 query 和完整的 _intent 对象，包含 domain、action、relation、evidence、binding、exclude。"
            + "query 必须原样截取用户消息中一个不含个人编号的连续片段。原文含编号时只复制编号一侧的相关原文，即使只是半句也不要补全，不能把编号两侧的内容拼接起来。binding 为空字符串，action=EXPLAIN。"
            + "返回值里的证据块带 [n] 引用编号，作答时须标注对应编号。"
            + "decision=ESCALATE 表示知识库无足够依据：此时不要编造政策，"
            + "如实告知用户知识库暂无相关规定，并建议转人工。"
            + "若工具返回错误（检索不可用），如实告知用户知识检索暂时不可用，不要当成「没有相关规定」。";

    /** 工具类不实例化。 */
    private KnowledgePrompt() {
    }
}
