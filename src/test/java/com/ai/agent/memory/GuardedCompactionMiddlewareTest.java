package com.ai.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 4.2 收益守卫判定单测：验证 G1（空/占位摘要拒绝）与 G2（无收益拒绝）的纯判定语义。
 *
 * <p>这些分支在真实对话中依赖摘要模型返回空串/失败，无法稳定自然触发；
 * 故直接对包级可见的 {@code guard()} 喂入等价输入，断言拒绝原因。生产代码行为不变。
 * 真实压缩放行/收缩/熔断的端到端证据见自测报告 E2E 部分。
 *
 * @author ai-cs-platform
 */
class GuardedCompactionMiddlewareTest {

    /** 无需真实依赖：guard() 是纯判定，构造器依赖仅用于拿到实例。 */
    private final GuardedCompactionMiddleware middleware =
            new GuardedCompactionMiddleware(() -> null, null, null, null, null, 0.3, 3, null);

    private static Msg summary(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .name(ConversationCompactor.SUMMARY_MSG_NAME)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Msg plain(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    @Test
    @DisplayName("G1: SDK 空摘要占位串 (Summary unavailable) 必须拒绝")
    void rejectsUnavailablePlaceholder() {
        String reason = middleware.guard(500, List.of(summary(
                "Here is a summary of the conversation to date:\n\n(Summary unavailable)")));
        assertEquals("placeholder_summary", reason);
    }

    @Test
    @DisplayName("G1: SDK 失败占位串 (Summarization failed: ...) 必须拒绝")
    void rejectsFailedPlaceholder() {
        String reason = middleware.guard(500, List.of(summary(
                "(Summarization failed: connection timeout)")));
        assertEquals("placeholder_summary", reason);
    }

    @Test
    @DisplayName("G1: 空摘要正文必须拒绝")
    void rejectsEmptySummary() {
        String reason = middleware.guard(500, List.of(summary("   ")));
        assertEquals("empty_summary", reason);
    }

    @Test
    @DisplayName("G1: 缺少摘要消息必须拒绝（无摘要可提交）")
    void rejectsMissingSummary() {
        String reason = middleware.guard(500, List.of(plain("some context without summary")));
        assertEquals("no_summary_message", reason);
    }

    @Test
    @DisplayName("G2: 压缩后未收缩（token 反而增加）必须拒绝")
    void rejectsNoShrink() {
        // 原文 100 token，压缩后塞入大量文本 → compactedTokens >= minAllowed(70) → 拒绝
        String reason = middleware.guard(100, List.of(summary("x".repeat(400))));
        assertEquals("no_shrink", reason);
    }

    @Test
    @DisplayName("放行: 摘要非空且显著收缩（低于原 70%）应通过")
    void passesWhenShrunk() {
        // 原文 500 token，摘要很短 → compactedTokens 远低于 350 → 放行
        String reason = middleware.guard(500, List.of(summary("用户偏好简洁回答。")));
        assertNull(reason);
    }

    @Test
    @DisplayName("修复 5: 拒绝计数按 cause 标签记录到 Micrometer（可被 Prometheus 抓取）")
    void rejectCounterRecordedByCause() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GuardedCompactionMiddleware instrumented = new GuardedCompactionMiddleware(
                () -> null, null, null, null, null, 0.3, 3, null, registry);
        instrumented.recordReject("no_shrink");
        instrumented.recordReject("no_shrink");
        instrumented.recordReject("empty_summary");

        assertEquals(2.0, registry.counter("aics.compaction.rejected", "cause", "no_shrink").count());
        assertEquals(1.0, registry.counter("aics.compaction.rejected", "cause", "empty_summary").count());
    }
}
