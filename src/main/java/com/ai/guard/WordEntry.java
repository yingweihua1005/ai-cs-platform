package com.ai.guard;

/**
 * 词库词条的 guard 包契约视图（守卫增强 D-GM-5）。
 *
 * <p>词条事实源在 MySQL（{@code guard_word} 表），由 service 层的词库服务加载后
 * 转成本记录交给 guard 包——guard 包不依赖 repository（ArchUnit 门禁），
 * 只认这个不可变数据契约。
 *
 * @param category 机审标签（content-political / content-porn / content-violence / content-abuse），
 *                 与内容复核类目枚举命名对齐
 * @param word     词条文本（模糊模式已按归一化形态入库）
 * @param fuzzy    true=FUZZY 模糊匹配（小写+繁简+去符号后子串命中）；false=EXACT 精确匹配
 * @param action   处置动作（BLOCK 硬红线 / SUSPICIOUS 进复核）
 * @author ai-cs-platform
 */
public record WordEntry(String category, String word, boolean fuzzy, RuleAction action) {

    /**
     * 紧凑构造校验：词条/类目/动作任一非法即抛异常（词库数据损坏在构建期暴露，不静默吞掉）。
     */
    public WordEntry {
        if (category == null || category.isBlank()) {
            throw new IllegalArgumentException("词库词条 category 不能为空");
        }
        if (word == null || word.isBlank()) {
            throw new IllegalArgumentException("词库词条 word 不能为空（category=" + category + "）");
        }
        if (action != RuleAction.BLOCK && action != RuleAction.SUSPICIOUS) {
            throw new IllegalArgumentException("词库词条 action 非法：" + action);
        }
    }

    /** EXACT 模式的诊断标签（进 guard 命中记录）。 */
    public String matchModeLabel() {
        return fuzzy ? "FUZZY" : "EXACT";
    }
}
