package com.ai.channel.wecom;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 企微流式推送节流累加器（tasks 7.8）。
 *
 * <p><b>为什么需要这个组件</b>：企微渠道限流 30 条/分钟（单会话），模型
 * delta 可能每秒十几片——逐片透传会立刻打爆限流并让用户端显示错乱。
 * 本组件把「模型增量」转成「渠道友好的全量推送」：
 * <ol>
 *   <li><b>累加</b>：delta 逐片累加为全量文本（StringWriter 同步累加，
 *       并发安全）；</li>
 *   <li><b>节流</b>：时间窗（默认 900ms，配置驱动）内多次 flush 合并成
 *       一次推送；窗口到期后的下一次 flush 才真正产出内容；</li>
 *   <li><b>截断</b>：推送内容按 UTF-8 字节安全截断（默认 20480，
 *       协议硬上限）——按字节而非字符，防多字节字符被截半产生乱码。</li>
 * </ol>
 *
 * <p><b>全量语义的天然幂等</b>：每次 flush 产出的都是「从头到当前位置」
 * 的全量文本——网络丢帧/乱序时后到的全量覆盖先到的，用户端不会出现
 * 重复或断裂（tasks 7.11 反向验证项的原理基础：直接转发增量才会错乱）。
 *
 * <p><b>线程模型</b>：模型 delta 回调线程（turnExecutor）调 append+tryFlush；
 * 渠道推送由调用方执行（本组件不碰网络）。节流状态用原子引用做乐观控制，
 * 竞态只会导致「多推一次」（内容仍是完整全量，幂等无害），不需要锁。
 *
 * @author ai-cs-platform
 */
@Slf4j
public class WecomStreamThrottleBuffer {

    /** UTF-8 后续字节掩码：后续字节始终满足 (b & 0xC0) == 0x80。 */
    private static final int UTF8_CONTINUATION_MASK = 0xC0;

    /** UTF-8 后续字节判定值：与掩码按位与的结果。 */
    private static final int UTF8_CONTINUATION_VALUE = 0x80;

    /** 时间窗（毫秒）：窗口内的 flush 只累加不产出。 */
    private final long windowMs;

    /** 单次推送内容字节上限（UTF-8）。 */
    private final int maxBytes;

    /** 全量文本累加缓冲（StringBuffer 线程安全）。 */
    private final StringBuffer buffer = new StringBuffer();

    /** 上次实际产出的时间戳（毫秒）；0 表示从未产出。 */
    private volatile long lastFlushAt = 0L;

    /**
     * 构造节流累加器。
     *
     * @param windowMs 时间窗（毫秒，如 900）
     * @param maxBytes 推送内容字节上限（如 20480）
     */
    public WecomStreamThrottleBuffer(long windowMs, int maxBytes) {
        this.windowMs = windowMs;
        this.maxBytes = maxBytes;
    }

    /**
     * 追加一片增量。
     *
     * <p>模型回调线程串行调用（同一轮次的 delta 顺序到达），StringBuffer
     * 提供并发兜底。
     *
     * @param delta 增量文本片段
     */
    public void append(String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        buffer.append(delta);
    }

    /**
     * 尝试产出本次应推送的全量内容（带节流）。
     *
     * <p>节流规则：距上次产出不足 windowMs 时返回 empty（内容继续累加，
     * 等下次窗口）；到期则返回当前全量文本（按字节截断后）。终态 flush
     * 用 {@link #flushFinal()} 不受窗口限制。
     *
     * @return 全量内容；节流期内返回 empty
     */
    public synchronized Optional2 tryFlush() {
        long now = System.currentTimeMillis();
        if (lastFlushAt != 0 && now - lastFlushAt < windowMs) {
            // 窗口内：跳过本次产出（内容已在缓冲，下个窗口合并推送）
            return Optional2.empty();
        }
        lastFlushAt = now;
        return Optional2.of(truncateToBytes(buffer.toString(), maxBytes));
    }

    /**
     * 终态产出：不受时间窗限制，直接返回当前全量（截断后）。
     *
     * <p>finish=true 后不可再更新同一 stream.id（协议硬约束），调用方
     * 产出后必须立即发送并停止本轮推送。
     *
     * @return 全量内容（按字节截断）
     */
    public synchronized String flushFinal() {
        lastFlushAt = System.currentTimeMillis();
        return truncateToBytes(buffer.toString(), maxBytes);
    }

    /**
     * 是否已产生过内容（轮次结束时无可发内容则跳过 finish 推送）。
     */
    public synchronized boolean hasContent() {
        return buffer.length() > 0;
    }

    /**
     * 按 UTF-8 字节安全截断：绝不把多字节字符截成半个（半个字符解码会产生
     * 替换符乱码）。从尾部逐字符回退直到字节数合规。
     *
     * @param s        原文
     * @param maxBytes 字节上限
     * @return 截断后的文本
     */
    static String truncateToBytes(String s, int maxBytes) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return s;
        }
        // 从 maxBytes 处回退，直到落在字符边界（UTF-8 后续字节以 10 开头）
        int cut = maxBytes;
        while (cut > 0 && (bytes[cut] & UTF8_CONTINUATION_MASK) == UTF8_CONTINUATION_VALUE) {
            cut--;
        }
        String result = new String(bytes, 0, cut, StandardCharsets.UTF_8);
        log.info("企微推送内容按字节截断：{} -> {} 字节", bytes.length, cut);
        return result;
    }

    /**
     * 极简 Optional（避免与本组件语义混淆的自定义容器；JDK Optional 不能
     * 携带「本次为何为空」的差异，这里只有两种结果，直接用可空字段更直白）。
     */
    public static final class Optional2 {
        private static final Optional2 EMPTY = new Optional2(null);
        private final String value;

        private Optional2(String value) {
            this.value = value;
        }

        static Optional2 empty() {
            return EMPTY;
        }

        static Optional2 of(String value) {
            return new Optional2(value);
        }

        /**
         * 是否有值。
         */
        public boolean present() {
            return value != null;
        }

        /**
         * 取值（present 时调用）。
         */
        public String get() {
            return value;
        }
    }
}
