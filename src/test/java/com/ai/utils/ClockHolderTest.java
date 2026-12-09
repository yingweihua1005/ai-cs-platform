package com.ai.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link ClockHolder} 单元测试：验证工具类的三个契约——业务时区常量、当前时间口径、
 * 测试时钟替换与恢复（防时钟泄漏）。
 *
 * @author ai-cs-platform
 */
class ClockHolderTest {

    /**
     * teardown 恢复系统时钟：任何用例 override 后都必须恢复，
     * 防止固定时钟泄漏影响同一 JVM 内的其他测试类。
     */
    @AfterEach
    void tearDown() {
        ClockHolder.reset();
    }

    /**
     * 业务时区必须是 Asia/Shanghai：与 MySQL 连接串 serverTimezone 口径对齐的契约。
     * 若有人误改此常量，本用例红。
     */
    @Test
    @DisplayName("业务时区为 Asia/Shanghai（与 JDBC serverTimezone 对齐）")
    void businessZoneShanghai() {
        assertEquals(ZoneId.of("Asia/Shanghai"), ClockHolder.BUSINESS_ZONE);
    }

    /**
     * now() 必须取固定时钟的时刻：验证 overrideForTest 生效，
     * 即 now() 真的走可替换的 Clock 而非散落的 LocalDateTime.now()。
     */
    @Test
    @DisplayName("now() 取自可替换时钟（override 后返回固定时刻）")
    void nowUsesInjectedClock() {
        LocalDateTime fixed = LocalDateTime.of(2026, 12, 9, 10, 0, 0);
        ClockHolder.overrideForTest(Clock.fixed(
                Instant.parse("2026-12-09T02:00:00Z"), ClockHolder.BUSINESS_ZONE));
        // 2026-12-09T02:00:00Z = 北京时间 10:00:00——验证时区换算同时被覆盖
        assertEquals(fixed, ClockHolder.now());
    }

    /**
     * reset() 恢复系统时钟：override 后 reset，now() 应重新前进（两次读取允许不等，
     * 但必须不等于被固定的旧时刻）。空过 slot 可能极小概率相等，这里用「不等于固定值」断言，
     * 固定值远离真实当前时刻（2026-12-09 为过去时间），稳定成立。
     */
    @Test
    @DisplayName("reset() 恢复系统时钟（不再返回固定时刻）")
    void resetRestoresSystemClock() {
        ClockHolder.overrideForTest(Clock.fixed(
                Instant.parse("2026-12-09T02:00:00Z"), ClockHolder.BUSINESS_ZONE));
        ClockHolder.reset();
        LocalDateTime now = ClockHolder.now();
        // 断言已脱离被固定的过去时刻（真实时钟在 2026-12-09 之后恒成立）
        assertEquals(false, now.equals(LocalDateTime.of(2026, 12, 9, 10, 0, 0)));
    }
}
