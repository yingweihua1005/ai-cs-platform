package com.ai.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 时间区间并集单元测试（spec observability-baseline「并行阶段时间口径」判据）。
 *
 * <p>覆盖并集算法的所有边界形态：完全重叠、部分重叠、首尾相接、乱序输入、单区间、
 * 含空档、无效/零长度区间过滤、累计与并集的恒等关系。全部纯函数，不依赖 Spring/DB——
 * 多实例部署下该算法无共享状态，单实例测试即可证明正确性。
 *
 * @author ai-cs-platform
 */
class IntervalUnionTest {

    /** 便捷构造区间。 */
    private static long[] iv(long start, long end) {
        return new long[]{start, end};
    }

    @Test
    @DisplayName("部分重叠：重叠段只算一次，并集 < 累计")
    void partiallyOverlapping() {
        // A[0,5] B[2,7] C[6,9] → 并集 [0,9]=9；累计 5+5+3=13
        IntervalUnion.Timing t = IntervalUnion.of(List.of(iv(0, 5), iv(2, 7), iv(6, 9)));
        assertEquals(9L, t.wallClockMs(), "墙钟并集应为 9ms（重叠区间不重复计）");
        assertEquals(13L, t.cumulativeMs(), "累计应为 5+5+3=13ms");
    }

    @Test
    @DisplayName("完全重叠：多条同区间并集等于单条长度")
    void fullyOverlapping() {
        // 3 个分支都占 [10,20]：并行跑同一时段，墙钟只过 10ms，累计 30ms
        IntervalUnion.Timing t = IntervalUnion.of(List.of(iv(10, 20), iv(10, 20), iv(10, 20)));
        assertEquals(10L, t.wallClockMs());
        assertEquals(30L, t.cumulativeMs());
    }

    @Test
    @DisplayName("首尾相接：相邻区间合并成一段，长度不变")
    void adjacentIntervals() {
        // [0,5] 与 [5,9] 相接不算空档，并集 9；累计也是 9
        IntervalUnion.Timing t = IntervalUnion.of(List.of(iv(0, 5), iv(5, 9)));
        assertEquals(9L, t.wallClockMs());
        assertEquals(9L, t.cumulativeMs());
    }

    @Test
    @DisplayName("乱序输入：先按起点排序再合并，结果与顺序无关")
    void outOfOrderInput() {
        IntervalUnion.Timing shuffled = IntervalUnion.of(List.of(iv(6, 9), iv(0, 5), iv(2, 7)));
        IntervalUnion.Timing sorted = IntervalUnion.of(List.of(iv(0, 5), iv(2, 7), iv(6, 9)));
        assertEquals(sorted.wallClockMs(), shuffled.wallClockMs());
        assertEquals(sorted.cumulativeMs(), shuffled.cumulativeMs());
        assertEquals(9L, shuffled.wallClockMs());
    }

    @Test
    @DisplayName("含空档：两段分离区间并集为两段长度之和")
    void disjointWithGap() {
        // [0,3] 与 [10,15]：中间 7ms 空档，并集 3+5=8；累计同为 8
        IntervalUnion.Timing t = IntervalUnion.of(List.of(iv(0, 3), iv(10, 15)));
        assertEquals(8L, t.wallClockMs());
        assertEquals(8L, t.cumulativeMs());
    }

    @Test
    @DisplayName("单区间：并集等于累计等于该区间长度（单分支口径自洽）")
    void singleInterval() {
        IntervalUnion.Timing t = IntervalUnion.of(List.of(iv(100, 135)));
        assertEquals(35L, t.wallClockMs());
        assertEquals(35L, t.cumulativeMs());
    }

    @Test
    @DisplayName("相含区间：小区间被大区间完全覆盖不额外计数")
    void nestedInterval() {
        // [0,100] 含 [20,30]：并集 100；累计 100+10=110
        IntervalUnion.Timing t = IntervalUnion.of(List.of(iv(0, 100), iv(20, 30)));
        assertEquals(100L, t.wallClockMs());
        assertEquals(110L, t.cumulativeMs());
    }

    @Test
    @DisplayName("无效项过滤：null / 零长度 / 倒置区间都不计入")
    void invalidAndZeroLengthFiltered() {
        // null、[5,5] 零长度、[9,2] 倒置全部过滤，只剩有效项
        IntervalUnion.Timing t = IntervalUnion.of(
                java.util.Arrays.asList(null, iv(5, 5), iv(9, 2), iv(0, 5), iv(3, 8)));
        assertEquals(8L, t.wallClockMs(), "仅有效区间 [0,5][3,8] 的并集");
        assertEquals(10L, t.cumulativeMs(), "仅有效区间累计 5+5");
    }

    @Test
    @DisplayName("空列表：并集与累计均为 0（无分支）")
    void emptyList() {
        assertEquals(0L, IntervalUnion.of(List.of()).wallClockMs());
        assertEquals(0L, IntervalUnion.of(null).cumulativeMs());
    }

    @Test
    @DisplayName("恒等关系：任意输入下 累计 >= 并集（重叠只会让差额增大）")
    void cumulativeAlwaysAtLeastWallClock() {
        List<List<long[]>> cases = List.of(
                List.of(iv(0, 5), iv(2, 7), iv(6, 9)),
                List.of(iv(0, 100), iv(20, 30), iv(50, 60)),
                List.of(iv(1, 2), iv(2, 3), iv(3, 4)),
                List.of(iv(0, 50)));
        for (List<long[]> intervals : cases) {
            IntervalUnion.Timing t = IntervalUnion.of(intervals);
            org.junit.jupiter.api.Assertions.assertTrue(t.cumulativeMs() >= t.wallClockMs(),
                    "累计应恒 >= 并集，实际 cumulative=" + t.cumulativeMs() + " wall=" + t.wallClockMs());
        }
    }
}
