package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 企微流式节流累加器测试（tasks 7.8）。
 *
 * <p>判据对应：增量累加为全量推送（客户端不出现重复/断裂文本）、
 * 高频增量不触发渠道限流（时间窗合并）、超长内容按字节安全截断
 * （不产生半个字符乱码）。
 *
 * @author ai-cs-platform
 */
class WecomStreamThrottleBufferTest {

    @Test
    @DisplayName("增量逐片累加，flush 产出的是从头到尾的全量文本")
    void appendAccumulatesToFullContent() {
        WecomStreamThrottleBuffer buf = new WecomStreamThrottleBuffer(0, 20480);
        buf.append("你好");
        buf.append("，");
        buf.append("万师傅");

        WecomStreamThrottleBuffer.Optional2 first = buf.tryFlush();
        assertTrue(first.present());
        // 全量语义：不是增量片段，是全量
        assertEquals("你好，万师傅", first.get());

        // 继续追加后再次 flush：仍是全量（含之前内容），不是增量
        buf.append("客服");
        WecomStreamThrottleBuffer.Optional2 second = buf.tryFlush();
        assertTrue(second.present());
        assertEquals("你好，万师傅客服", second.get());
    }

    @Test
    @DisplayName("时间窗节流：窗口内的 flush 不产出（合并推送）")
    void throttleSuppressesWithinWindow() throws Exception {
        // 300ms 窗口
        WecomStreamThrottleBuffer buf = new WecomStreamThrottleBuffer(300, 20480);
        buf.append("第一段");
        assertTrue(buf.tryFlush().present(), "首次 flush 立即产出");

        buf.append("第二段");
        // 立即再次 flush：窗口内，不产出
        assertFalse(buf.tryFlush().present(), "窗口内 flush 应被节流");

        // 等窗口过去
        Thread.sleep(320);
        buf.append("第三段");
        WecomStreamThrottleBuffer.Optional2 after = buf.tryFlush();
        assertTrue(after.present(), "窗口过后 flush 产出");
        // 产出的是合并后的全量：三段都在
        assertEquals("第一段第二段第三段", after.get());
    }

    @Test
    @DisplayName("flushFinal 不受窗口限制，直接产出全量")
    void flushFinalBypassesWindow() throws Exception {
        WecomStreamThrottleBuffer buf = new WecomStreamThrottleBuffer(60_000, 20480);
        buf.append("内容");
        buf.tryFlush();
        buf.append("尾巴");
        // 窗口很长，tryFlush 必被节流；flushFinal 不受限制
        assertFalse(buf.tryFlush().present());
        assertEquals("内容尾巴", buf.flushFinal());
    }

    @Test
    @DisplayName("按 UTF-8 字节安全截断：中文不被截半")
    void truncateByBytesSafeForMultibyte() {
        // 10 个汉字 = 30 UTF-8 字节；上限 28 字节应截到 9 个字（27 字节），不产生半个字符
        String tenChars = "一二三四五六七八九十";
        String cut = WecomStreamThrottleBuffer.truncateToBytes(tenChars, 28);
        assertEquals(27, cut.getBytes(StandardCharsets.UTF_8).length);
        assertEquals("一二三四五六七八九", cut);
        // 截断结果可无损解码（没有替换符）
        assertFalse(cut.contains("\uFFFD"), "不得出现半个字符的替换符乱码");
    }

    @Test
    @DisplayName("按 UTF-8 字节安全截断：混合中英文与 emoji")
    void truncateMixedContent() {
        // "abc你好🙂!" = 3 + 6 + 4 + 1 = 14 字节；上限 11 → 截在 "abc你好"（9 字节）
        String mixed = "abc你好🙂!";
        String cut = WecomStreamThrottleBuffer.truncateToBytes(mixed, 11);
        assertEquals("abc你好", cut);
        assertFalse(cut.contains("\uFFFD"));
    }

    @Test
    @DisplayName("空增量与 null 不影响累加")
    void appendNullSafe() {
        WecomStreamThrottleBuffer buf = new WecomStreamThrottleBuffer(0, 20480);
        buf.append(null);
        buf.append("");
        assertFalse(buf.hasContent());
        buf.append("内容");
        assertTrue(buf.hasContent());
    }
}
