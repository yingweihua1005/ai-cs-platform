package com.ai.guard;

/**
 * 词库命中结果：AC 自动机在判定文本上的一次词条命中（守卫增强 D-GM-5）。
 *
 * <p>携带诊断与运营统计需要的全部事实：命中的词条、类目、处置动作、匹配模式，
 * 以及命中区间（<b>归一化搜索文本上的偏移</b>——归一化会改变偏移量，与原文坐标
 * 不一一对应，诊断展示时按"近似位置"理解，与既有剥离逻辑"不换算坐标"的取舍一致）。
 *
 * @param entry    命中的词条契约
 * @param start    命中起点（对应搜索文本上的下标，含）
 * @param end      命中终点（不含）
 * @param fuzzyHit 是否命中于模糊归一路径（true=去符号归一后命中；false=精确归一后命中）
 * @author ai-cs-platform
 */
public record WordMatch(WordEntry entry, int start, int end, boolean fuzzyHit) {

    /** 词条文本（便捷取值）。 */
    public String word() {
        return entry.word();
    }

    /** 机审标签（便捷取值）。 */
    public String category() {
        return entry.category();
    }
}
