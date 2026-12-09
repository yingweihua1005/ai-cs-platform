package com.ai.utils;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 全工程统一时钟（tasks 0.1 utils 包收口）。
 *
 * <p><b>为什么需要它</b>：多实例部署下各 Pod 可能处于不同系统时区（UTC / CST 混部是常态），
 * 业务代码直接 {@code LocalDateTime.now()} 会拿到 JVM 默认时区的时间，跨实例对比会出现
 * 同一时刻两个口径。本类把「业务时间一律取 Asia/Shanghai」收敛到一处，与 MySQL 连接串
 * {@code serverTimezone=Asia/Shanghai}（JDBC 层口径）对齐。
 *
 * <p><b>既有使用方</b>：TokenUsageService 的日额度分桶（yyyyMMdd）必须全实例同口径，
 * 否则跨天重置时刻各实例不一致。新代码取业务时间一律走本类，禁止散落
 * {@code ZoneId.of("Asia/Shanghai")}。
 *
 * <p><b>可测性</b>：Clock 可注入——单测用 {@code Clock.fixed} 构造确定时刻，不依赖真实时钟。
 *
 * @author ai-cs-platform
 */
public final class ClockHolder {

    /** 业务时区：与 MySQL 连接串 serverTimezone=Asia/Shanghai 对齐。 */
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** 系统默认时钟（生产用）；单测可替换为固定时钟。 */
    private static volatile Clock clock = Clock.system(BUSINESS_ZONE);

    private ClockHolder() {
        // 工具类禁止实例化
    }

    /**
     * 取当前业务时间（Asia/Shanghai 口径）。
     *
     * <p>调用时机：任何需要「现在」的业务逻辑（创建时间、过期判定、分桶键）。
     * 返回值语义与 {@code LocalDateTime.now(BUSINESS_ZONE)} 一致。
     *
     * @return 当前时刻（业务时区）
     */
    public static LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /**
     * 替换全局时钟（仅测试用：固定时刻断言 / 并发场景时钟推进）。
     *
     * @param replacement 新时钟；生产代码不得调用本方法
     */
    public static void overrideForTest(Clock replacement) {
        clock = replacement;
    }

    /**
     * 恢复系统时钟（测试 teardown 调用，防时钟泄漏影响后续用例）。
     */
    public static void reset() {
        clock = Clock.system(BUSINESS_ZONE);
    }
}
