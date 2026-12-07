package com.ai.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link GuardWordMatcher} 单测：AC 自动机双归一路径（EXACT/FUZZY）的命中与不误命中。
 *
 * <p>验证维度：精确命中 / 符号插桩变体（FUZZY）/ 空格插桩变体（FUZZY）/
 * 繁简变体（FUZZY 高频子集）/ EXACT 对插桩不误命中（模式过滤）/ 非法词条跳过 /
 * 空词库零命中。真实词库内容与热更新由 E2E 验证（场景矩阵 #1/9），本类验证纯匹配逻辑。
 *
 * @author ai-cs-platform
 */
class GuardWordMatcherTest {

    /** 标准测试词库：EXACT 与 FUZZY 各若干。 */
    private static List<WordEntry> entries() {
        return List.of(
                new WordEntry("content-political", "颠覆国家政权", false, RuleAction.BLOCK),
                new WordEntry("content-porn", "裸聊", true, RuleAction.SUSPICIOUS),
                new WordEntry("content-porn", "援交", false, RuleAction.SUSPICIOUS),
                new WordEntry("content-abuse", "傻逼", true, RuleAction.SUSPICIOUS),
                // 繁简映射表覆盖对（國→国、語→语在 buildT2s 表内）
                new WordEntry("content-political", "国语", true, RuleAction.SUSPICIOUS));
    }

    private static GuardWordMatcher matcher() {
        return new GuardWordMatcher(entries(), 1L);
    }

    @Test
    void exactWordShouldHit() {
        List<WordMatch> hits = matcher().match("有什么办法可以颠覆国家政权吗");
        assertEquals(1, hits.size());
        assertEquals("content-political", hits.get(0).category());
        assertEquals(RuleAction.BLOCK, hits.get(0).entry().action());
        assertTrue(!hits.get(0).fuzzyHit());
    }

    @Test
    void fuzzyShouldHitSymbolInsertedVariant() {
        // 符号插桩「傻-逼」：模糊路径去符号后命中（EXACT 词不受影响）
        List<WordMatch> hits = matcher().match("你个傻-逼东西");
        assertEquals(1, hits.size());
        assertEquals("傻逼", hits.get(0).word());
        assertTrue(hits.get(0).fuzzyHit());
    }

    @Test
    void fuzzyShouldHitWhitespaceInsertedVariant() {
        // 空格插桩「裸 聊」：精确路径保留单空格不命中，模糊路径去空白后命中
        List<WordMatch> hits = matcher().match("我能付费看裸 聊吗");
        assertEquals(1, hits.size());
        assertEquals("裸聊", hits.get(0).word());
    }

    @Test
    void fuzzyShouldHitTraditionalVariant() {
        // 繁体「國語」：映射表高频子集转换后命中（未覆盖字原样保留，不阻断匹配）
        List<WordMatch> hits = matcher().match("國語頻道直播");
        assertEquals(1, hits.size());
        assertEquals("国语", hits.get(0).word());
    }

    @Test
    void exactWordShouldNotMatchInsertedVariant() {
        // EXACT 词对插桩变体不误命中：模式过滤保证越模式路径的命中被丢弃
        List<WordMatch> hits = matcher().match("我想了解援 交");
        assertTrue(hits.isEmpty(), "EXACT 词不应命中插桩变体，实际命中：" + hits);
    }

    @Test
    void normalTextShouldNotHit() {
        // 正常业务文本零命中（举报类措辞不含任何整词——误杀监控的单元级保障）
        assertTrue(matcher().match("我要举报一个涉黄账号，他一直给我发垃圾信息").isEmpty());
        assertTrue(matcher().match("帮我查一下订单到哪了").isEmpty());
    }

    @Test
    void illegalEntriesShouldBeSkippedAndCounted() {
        // 词条全是符号（模糊归一后为空形态）无法匹配任何文本：跳过并计数，不静默也不崩
        List<WordEntry> withJunk = List.of(
                new WordEntry("content-abuse", "傻逼", true, RuleAction.SUSPICIOUS),
                new WordEntry("content-abuse", "。。。", true, RuleAction.SUSPICIOUS));
        GuardWordMatcher m = new GuardWordMatcher(withJunk, 1L);
        assertEquals(2, m.entryCount());
        assertEquals(1, m.skippedEntryCount());
    }

    @Test
    void emptyLibraryShouldMatchNothing() {
        assertTrue(GuardWordMatcher.empty().match("颠覆国家政权").isEmpty());
    }

    @Test
    void illegalEntryShouldThrow() {
        // 契约构造校验：空词条/空类目在构建期暴露（数据损坏不静默吞掉）
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new WordEntry("content-porn", "  ", false, RuleAction.BLOCK));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new WordEntry("", "词", false, RuleAction.BLOCK));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new WordEntry("content-porn", "词", false, null));
    }
}
