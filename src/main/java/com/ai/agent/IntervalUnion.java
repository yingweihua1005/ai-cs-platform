package com.ai.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 时间区间并集计算（spec observability-baseline「并行阶段时间口径」判据的纯逻辑载体）。
 *
 * <p><b>要解决的问题</b>：一轮混合轮内有多个并行执行的模型分支，每个分支占用一段
 * 墙钟区间 {@code [startMs, endMs)}。若把各分支耗时简单累加，重叠执行的时间会被重复
 * 计入，导致"模型阶段耗时"虚高（并行 3 个各 5s 的分支，墙钟可能只过了 5~6s，累加却是 15s）。
 * 正确的墙钟口径是<b>区间并集</b>：把所有区间投影到同一条时间轴，重叠/相含部分只算一次。
 *
 * <p><b>两个口径同时保留</b>（spec「墙钟耗时取区间并集……同时保留累计耗时字段」）：
 * <ul>
 *   <li>{@code wallClockMs} —— 并集长度，反映"用户实际等了多久"，写 {@code turn_diagnostic.total_ms}；</li>
 *   <li>{@code cumulativeMs} —— 各区间长度之和，反映"总共烧了多少计算时间"，写诊断 detail_json。</li>
 * </ul>
 *
 * <p><b>纯函数、无状态</b>：不依赖 Spring、不依赖存储，输入不可变、输出确定，所有分支可离线单测；
 * 不满足多实例共享状态约束（本类不持有任何跨请求状态）。
 *
 * @author ai-cs-platform
 */
public final class IntervalUnion {

    /** 工具类禁止实例化。 */
    private IntervalUnion() {
    }

    /**
     * 时间口径计算结果：墙钟并集 + 累计和。
     *
     * @param wallClockMs 区间并集长度（毫秒，重叠只算一次）
     * @param cumulativeMs 各有效区间长度之和（毫秒，重叠重复计入）
     */
    public record Timing(long wallClockMs, long cumulativeMs) {
    }

    /**
     * 计算一组时间区间的并集与累计值。
     *
     * <p><b>入参约定</b>：每个元素为长度 2 的 {@code long[]}，{@code [0]=startMs}、
     * {@code [1]=endMs}，均为相对同一时基（{@link System#currentTimeMillis()}）的绝对毫秒。
     * 无效区间（null、长度≠2、end&lt;start）被跳过；零长度区间（start==end，如被槽位门
     * 拦截、根本没启动模型的分支）对两个口径都不贡献——符合"模型阶段耗时不计无模型调用的分支"。
     *
     * <p><b>并集算法</b>：按起点升序排序后线性扫描，当前区间 {@code [curStart, curEnd]} 与
     * 下一区间起点比较——若 {@code nextStart <= curEnd}（重叠或首尾相接）则合并，取较大右端点；
     * 否则结算当前区间长度、开启新段。相加各段长度得墙钟并集。复杂度 O(n log n)。
     *
     * @param intervals 区间列表（可含 null/无效项，会被过滤）
     * @return 时间口径结果；无有效区间时两值均为 0
     */
    public static Timing of(List<long[]> intervals) {
        // 1) 过滤 + 校验：只保留正长度区间；无效项静默跳过（观测数据，不能因脏数据让轮次失败）
        List<long[]> valid = new ArrayList<>();
        long cumulative = 0L;
        if (intervals != null) {
            for (long[] interval : intervals) {
                if (interval == null || interval.length < 2) {
                    continue;
                }
                long start = interval[0];
                long end = interval[1];
                if (end <= start) {
                    // 零长度/倒置：不计入并集也不计入累计（无模型工作或脏数据）
                    continue;
                }
                valid.add(new long[]{start, end});
                // 累计口径：逐段长度直接相加，重叠部分重复计入——这是与并集的唯一差别
                cumulative += end - start;
            }
        }
        if (valid.isEmpty()) {
            return new Timing(0L, 0L);
        }

        // 2) 按起点排序（起点相同则按终点，保证扫描稳定可回归）
        valid.sort(Comparator.comparingLong((long[] a) -> a[0]).thenComparingLong(a -> a[1]));

        // 3) 线性扫描合并重叠/相含区间：重叠段只保留最远右端点，避免重复计数
        long wallClock = 0L;
        long curStart = valid.get(0)[0];
        long curEnd = valid.get(0)[1];
        for (int i = 1; i < valid.size(); i++) {
            long nextStart = valid.get(i)[0];
            long nextEnd = valid.get(i)[1];
            if (nextStart <= curEnd) {
                // 重叠或首尾相接：并入当前段，右端点取两者较大值（处理完全相含的区间）
                curEnd = Math.max(curEnd, nextEnd);
            } else {
                // 出现空档：当前段已闭合，结算其长度并开启下一段
                wallClock += curEnd - curStart;
                curStart = nextStart;
                curEnd = nextEnd;
            }
        }
        // 循环结束后最后一段尚未结算，补上
        wallClock += curEnd - curStart;
        return new Timing(wallClock, cumulative);
    }
}
