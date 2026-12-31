package com.ai.knowledge;

/**
 * 知识检索的系统提示词约定段（R2）。
 *
 * <p><b>为什么单独抽成常量类</b>：主 Agent（{@code HarnessAgentRuntime}）与领域 Agent
 * （{@code DomainAgentRegistry}）都要挂同一个工具，提示词必须<b>逐字节相同</b>——
 * 两处各写一份必然漂移，漂移后同一个问题在主 Agent 与领域 Agent 上会得到不同的检索纪律
 * （一处要求标注引用编号、另一处不要求），排障时无法归因。
 *
 * <p><b>为什么不在基础 prompt 里常驻</b>：总开关 {@code ai.cs.knowledge.enabled=false} 时
 * 行为必须与 R2 前逐字节一致（spec Req 9 灰度回退语义）。若把本段写进基础 prompt，
 * 关闭开关后模型仍会看到「调用 search_knowledge」的指令却找不到该工具，
 * 产生「工具不存在」的困惑甚至幻觉。因此本段只在开关开启时追加。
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
            + "必须先调用 search_knowledge 拿到依据再作答，不要凭记忆或推测回答平台政策。"
            + "query 用用户的原问题或核心关键词，不要改写。"
            + "返回值里的证据块带 [n] 引用编号，作答时须标注对应编号。"
            + "decision=ESCALATE 表示知识库无足够依据：此时不要编造政策，"
            + "如实告知用户知识库暂无相关规定，并建议转人工。"
            + "若工具返回错误（检索不可用），如实告知用户知识检索暂时不可用，不要当成「没有相关规定」。";

    /** 工具类不实例化。 */
    private KnowledgePrompt() {
    }
}
