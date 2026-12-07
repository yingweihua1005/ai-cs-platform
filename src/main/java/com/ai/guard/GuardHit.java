package com.ai.guard;

/**
 * 守卫命中记录：一条规则或一个词条在判定文本上命中的最小信息（tasks §5.1 + 守卫增强 D-GM-5）。
 *
 * <p>两种命中来源共用本记录：
 * <ul>
 *   <li><b>yml 正则规则命中</b>：{@code word == null}，只有 ruleId / action；</li>
 *   <li><b>词库词条命中</b>：{@code word != null}，ruleId 约定为 {@code word:<category>}，
 *       并携带 category / word / fuzzy 供命中共表（guard_word_hit）统计与运营分布查询。</li>
 * </ul>
 *
 * <p><b>刻意不带命中区间</b>：剥离（SANITIZE）不靠这里的坐标，而是在净化阶段对净化文本
 * 重新执行 SUSPICIOUS 模式/词条的替换——归一化（NFKC/去零宽/折叠空白）会改变偏移量，
 * 把归一化坐标映射回原文极易出错；重新匹配是确定性且无坐标换算风险的方案。
 *
 * @param ruleId   命中规则 id；词条命中时为 {@code word:<category>} 形态
 * @param action   命中处置级别（BLOCK / SUSPICIOUS）
 * @param category 词条机审标签；正则命中为 null
 * @param word     命中的词条文本；正则命中为 null（正则模式不进词库统计）
 * @param fuzzy    词条是否 FUZZY 模式命中；正则命中为 null
 * @author ai-cs-platform
 */
public record GuardHit(String ruleId, RuleAction action, String category, String word, Boolean fuzzy) {

    /**
     * 兼容构造器：既有正则命中调用点（无词库信息）继续可用。
     *
     * @param ruleId 规则 id
     * @param action 处置级别
     */
    public GuardHit(String ruleId, RuleAction action) {
        this(ruleId, action, null, null, null);
    }

    /**
     * 词条命中构造器（词库命中专用）。
     *
     * @param entry    词条契约
     * @param action   处置级别
     */
    public GuardHit(WordEntry entry, RuleAction action) {
        this("word:" + entry.category(), action, entry.category(), entry.word(), entry.fuzzy());
    }

    /** 是否词条命中（用于命中共表过滤：只有词条命中才进词库统计）。 */
    public boolean isWordHit() {
        return word != null && !word.isBlank();
    }
}
