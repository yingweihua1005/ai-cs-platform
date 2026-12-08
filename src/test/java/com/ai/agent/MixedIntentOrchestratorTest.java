package com.ai.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.agent.intent.IntentResult;
import com.ai.agent.intent.SlotExtractor;
import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 混合意图编排器单元测试（tasks 5.1/5.2/5.3 判据的纯逻辑部分）。
 *
 * <p>编排器专为可单测设计：SubtaskExecutor 函数注入（不依赖 HarnessAgentRuntime）、
 * SubtaskObserver no-op 注入（不依赖事件与诊断落库）——超时/降级/截断/门/汇总/指标
 * 全部可以离线验证，不烧真实模型调用（真实链路行为由 E2E turn 226~229 覆盖）。
 *
 * <p>本测试覆盖：
 * <ul>
 *   <li>5.1 分支上限截断：4 标签只执行前 3，汇总带截断提示；</li>
 *   <li>5.2 分支独立超时：慢分支到点降级话术参与汇总，快分支结果不受影响；</li>
 *   <li>5.2 单分支异常降级不拖累：异常分支按固定话术参与汇总，其余分支照常返回；</li>
 *   <li>5.2 指标：aics_orchestration_branch_total{tag,status} 按 success/gated/error 计数；</li>
 *   <li>5.3 槽位门按分支拦截：缺号只拦 ORDER 分支（澄清话术参与汇总），GENERAL 分支照常；</li>
 *   <li>5.4 空答复按失败：模型输出空白的分支不冒充成功，汇总用降级话术。</li>
 * </ul>
 */
class MixedIntentOrchestratorTest {

    /** 被测编排器。 */
    private MixedIntentOrchestrator orchestrator;

    /** 指标注册器（断言 branch_total 计数）。 */
    private SimpleMeterRegistry meterRegistry;

    /** 槽位抽取器（门判据）。 */
    private SlotExtractor slotExtractor;

    /** 测试配置（超时与上限直接写小/写大便于构造）。 */
    private AiCsProperties properties;

    /** 分支事件计数器（started/finished 观察者调用次数）。 */
    private AtomicInteger startedCount;

    private AtomicInteger finishedCount;

    @BeforeEach
    void setUp() {
        properties = new AiCsProperties();
        // 超时 1 秒（构造慢分支降级）；上限 3（对齐生产默认，验证截断）
        properties.getAgent().getMultiAgent().setSubtaskTimeoutSeconds(1);
        properties.getAgent().getMultiAgent().setMaxSubtasks(3);
        properties.getAgent().getIntent()
                .setOrderNoPattern("[A-Za-z]\\d{3}(?!\\d)|[A-Za-z]{1,4}-?\\d{6,12}(?:-\\d{2,6})?");
        properties.getAgent().getIntent()
                .setOrderClarifyText("请提供订单号，我来帮您查询{tag}。");
        meterRegistry = new SimpleMeterRegistry();
        slotExtractor = new SlotExtractor(properties, new com.fasterxml.jackson.databind.ObjectMapper());
        orchestrator = new MixedIntentOrchestrator(properties, slotExtractor, meterRegistry);
        startedCount = new AtomicInteger();
        finishedCount = new AtomicInteger();
    }

    /** no-op 观察者（只计数，不落库）。 */
    private MixedIntentOrchestrator.SubtaskObserver countingObserver() {
        return new MixedIntentOrchestrator.SubtaskObserver() {
            @Override
            public void onStart(String tag) {
                startedCount.incrementAndGet();
            }

            @Override
            public void onFinish(MixedIntentOrchestrator.SubtaskOutcome outcome) {
                finishedCount.incrementAndGet();
            }
        };
    }

    /** 三标签混合意图（ORDER 缺号 + TICKET；城市槽位与订单号与本测试无关）。 */
    private IntentResult mixedIntent(String... tags) {
        return new IntentResult(List.of(tags), null,
                com.ai.agent.intent.IntentResult.OrderNoSource.NONE, null, false);
    }

    @Test
    @DisplayName("5.1 分支上限截断：4 标签只执行前 3，汇总带截断提示")
    void truncatesBeyondMaxSubtasks() {
        // 4 标签：上限 3，ORDER 缺号会被门拦（不消耗 executor），其余 3 个各执行一次
        AtomicInteger executed = new AtomicInteger();
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("ORDER", "TICKET", "GEO", "WEATHER"),
                "查下订单，报下工单，看下城市和天气",
                tag -> {
                    executed.incrementAndGet();
                    return tag + " 的答复";
                },
                countingObserver());

        // 4 标签截断为 3 分支；executor 只被未拦截的分支调用（见截断语义）
        assertEquals(3, result.outcomes().size(), "4 标签应截断为 3 分支");
        assertTrue(result.truncated(), "应标记截断");
        assertTrue(result.answer().contains(MixedIntentOrchestrator.TRUNCATED_TEXT),
                "汇总尾部应有截断提示");
        // 事件观察者收到每个分支的 started/finished（含被门拦的分支）
        assertEquals(3, startedCount.get());
        assertEquals(3, finishedCount.get());
    }

    @Test
    @DisplayName("5.2 分支独立超时：慢分支降级话术参与汇总，快分支不受影响")
    void slowBranchTimesOutOthersSucceed() throws Exception {
        // ORDER 分支睡 4 秒（超时 1s+2s=3s，留 1s 明确余量必触发 orTimeout）；
        // 原 3s 正好卡在超时边界，全量并行时调度抖动会让 sleep 先完成导致 flaky。
        // TICKET 分支立即返回
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("ORDER", "TICKET"),
                "查下订单 ORD-202611-0038 再报下我的工单",
                tag -> {
                    if ("ORDER".equals(tag)) {
                        Thread.sleep(4000);
                    }
                    return tag + " 的答复";
                },
                countingObserver());

        assertEquals(2, result.outcomes().size());
        // 超时分支失败但不拖累快分支
        assertEquals(1, result.succeeded(), "TICKET 分支应成功");
        assertEquals(1, result.failed(), "ORDER 分支应超时降级");
        // 超时分支的 failure 以 timeout 开头（诊断与指标据此归因）
        MixedIntentOrchestrator.SubtaskOutcome timedOut = result.outcomes().stream()
                .filter(o -> "ORDER".equals(o.tag())).findFirst().orElseThrow();
        assertTrue(timedOut.failure() != null && timedOut.failure().startsWith("timeout"),
                "超时分支 failure 应标记 timeout 前缀，实际=" + timedOut.failure());
        // 汇总：超时分支展示降级话术，TICKET 分支展示真实答复
        assertTrue(result.answer().contains(MixedIntentOrchestrator.DEGRADED_TEXT));
        assertTrue(result.answer().contains("TICKET 的答复"));
        // 指标：ORDER=timeout，TICKET=success
        assertEquals(1.0, meterRegistry.get("aics_orchestration_branch_total")
                .tag("tag", "ORDER").tag("status", "timeout").counter().count());
        assertEquals(1.0, meterRegistry.get("aics_orchestration_branch_total")
                .tag("tag", "TICKET").tag("status", "success").counter().count());
    }

    @Test
    @DisplayName("5.2 单分支异常降级不拖累：异常分支按固定话术参与汇总，其余照常")
    void errorBranchDegradesOthersSucceed() {
        // ORDER 缺号会先被门拦——这里特殊构造带号消息让 ORDER 走 executor 再抛异常
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("ORDER", "TICKET"),
                "查下订单 ORD-202611-0038 再报下我的工单",
                tag -> {
                    if ("ORDER".equals(tag)) {
                        throw new IllegalStateException("MCP server 连接失败（模拟）");
                    }
                    return tag + " 的答复";
                },
                countingObserver());

        assertEquals(1, result.succeeded());
        assertEquals(1, result.failed());
        // 异常分支 failure 记异常摘要（不含完整堆栈），指标计 error
        MixedIntentOrchestrator.SubtaskOutcome failed = result.outcomes().stream()
                .filter(o -> "ORDER".equals(o.tag())).findFirst().orElseThrow();
        assertEquals("IllegalStateException", failed.failure());
        assertEquals(1.0, meterRegistry.get("aics_orchestration_branch_total")
                .tag("tag", "ORDER").tag("status", "error").counter().count());
        assertTrue(result.answer().contains("TICKET 的答复"), "正常分支答复不受拖累");
        assertFalse(result.allFailed(), "整轮不因单分支失败而全失败");
    }

    @Test
    @DisplayName("5.3 槽位门按分支拦截：缺号只拦 ORDER，GENERAL 分支照常回答")
    void gateInterceptsOnlyOrderBranch() {
        // 与 E2E turn 226 同句式：ORDER 缺号 → 门拦（澄清话术参与汇总）；GENERAL 照常执行
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("ORDER", "GENERAL"),
                "查下订单顺便问下退货政策",
                tag -> tag + " 的答复",
                countingObserver());

        assertEquals(2, result.outcomes().size());
        MixedIntentOrchestrator.SubtaskOutcome order = result.outcomes().stream()
                .filter(o -> "ORDER".equals(o.tag())).findFirst().orElseThrow();
        MixedIntentOrchestrator.SubtaskOutcome general = result.outcomes().stream()
                .filter(o -> "GENERAL".equals(o.tag())).findFirst().orElseThrow();
        // 门拦分支：不启动 Agent（executor 不被调用滴该分支）、澄清话术参与汇总
        assertFalse(order.succeeded(), "门拦分支应为 gated 失败形态");
        assertTrue(order.answer().contains("请提供订单号"), "门拦分支答复=澄清话术，实际=" + order.answer());
        assertEquals("gated", MixedIntentOrchestrator.statusOf(order));
        // GENERAL 分支照常成功
        assertTrue(general.succeeded());
        assertEquals("success", MixedIntentOrchestrator.statusOf(general));
        // 指标：ORDER=gated，GENERAL=success
        assertEquals(1.0, meterRegistry.get("aics_orchestration_branch_total")
                .tag("tag", "ORDER").tag("status", "gated").counter().count());
        // 汇总顺序 = 标签顺序（ORDER 在前）
        assertTrue(result.answer().indexOf("【订单查询】") < result.answer().indexOf("【其他问题】"));
    }

    @Test
    @DisplayName("5.3 门内 fail-open：句中有疑似 ID token 时分支放行走 executor")
    void gateFailOpenBranchProceeds() {
        // 8 位纯数字：严格正则不识别但像号（与 E2E fail-open 同口径）——ORDER 分支放行
        AtomicInteger orderExecuted = new AtomicInteger();
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("ORDER", "GENERAL"),
                "查下订单 2026110077777 发到哪了，顺便问下退货政策",
                tag -> {
                    if ("ORDER".equals(tag)) {
                        orderExecuted.incrementAndGet();
                    }
                    return tag + " 的答复";
                },
                countingObserver());

        MixedIntentOrchestrator.SubtaskOutcome order = result.outcomes().stream()
                .filter(o -> "ORDER".equals(o.tag())).findFirst().orElseThrow();
        assertTrue(order.succeeded(), "fail-open 放行的 ORDER 分支应执行成功");
        assertEquals(1, orderExecuted.get(), "ORDER 分支应被 executor 真实执行");
    }

    @Test
    @DisplayName("5.4 空答复按失败：模型输出空白的分支不冒充成功，汇总用降级话术")
    void emptyAnswerCountsAsFailure() {
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("TICKET", "GENERAL"),
                "查下我的工单顺便问点别的",
                tag -> "TICKET".equals(tag) ? "   " : "正常答复",
                countingObserver());

        MixedIntentOrchestrator.SubtaskOutcome ticket = result.outcomes().stream()
                .filter(o -> "TICKET".equals(o.tag())).findFirst().orElseThrow();
        assertFalse(ticket.succeeded(), "空白答复不应算成功");
        assertEquals("empty_answer", ticket.failure());
        assertEquals("empty", MixedIntentOrchestrator.statusOf(ticket));
        // 汇总时空答复分支用降级话术占位（不给用户空段落）
        assertTrue(result.answer().contains(MixedIntentOrchestrator.DEGRADED_TEXT));
        assertTrue(result.answer().contains("正常答复"));
    }

    @Test
    @DisplayName("5.4 汇总模板：按标签顺序拼接中文域头，无 LLM 润色（确定性可回归）")
    void mergeIsDeterministicTemplate() {
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("TICKET", "ORDER", "GENERAL"),
                "查下我的工单，然后查下订单 2026110077777，顺便问点别的",
                tag -> tag + " 的答复",
                countingObserver());

        // 汇总 = 标签顺序拼接，分支头中文域标签
        String expected = "【工单服务】\nTICKET 的答复\n\n【订单查询】\nORDER 的答复\n\n【其他问题】\nGENERAL 的答复";
        assertEquals(expected, result.answer(), "汇总应为确定性模板拼接（无 LLM 润色）");
    }

    @Test
    @DisplayName("8.1 并行阶段时间口径：重叠分支的墙钟并集 < 累计和，且两者都落进 MergeResult")
    void parallelTimingUsesUnionNotSum() {
        // 三个分支各睡 200ms 并行执行（几乎同时起止）→ 墙钟并集≈200ms，累计≈600ms。
        // 若误用简单累加，wallClock 会接近累计（虚高 3 倍）——这正是 spec 要防的口径错误。
        MixedIntentOrchestrator.MergeResult result = orchestrator.orchestrate(
                mixedIntent("TICKET", "GEO", "WEATHER"),
                "报下工单，看下城市，查下天气",
                tag -> {
                    Thread.sleep(200);
                    return tag + " 的答复";
                },
                countingObserver());

        long wall = result.wallClockMs();
        long cumulative = result.cumulativeMs();
        // 累计 = 三段实际耗时之和，应接近 600ms（每分支约 200ms）
        assertTrue(cumulative >= 500 && cumulative <= 1500,
                "累计应为三分支耗时之和（约 600ms），实际=" + cumulative);
        // 墙钟并集应显著小于累计——三个分支并行，重叠段只算一次
        assertTrue(wall < cumulative,
                "并行分支墙钟并集应小于累计，实际 wall=" + wall + " cumulative=" + cumulative);
        // 墙钟并集不应离谱到 0（分支确实各跑了一阵），且不应超过累计
        assertTrue(wall > 0 && wall <= cumulative,
                "墙钟并集应在 (0, cumulative] 区间，实际 wall=" + wall);
    }

    @Test
    @DisplayName("5.2 statusOf 五态映射：success/gated/empty/timeout/error 单一口径")
    void statusOfCoversFiveStates() {
        assertTrue(MixedIntentOrchestrator.statusOf(
                new MixedIntentOrchestrator.SubtaskOutcome("ORDER", true, "ok", 1, null)).equals("success"));
        assertTrue(MixedIntentOrchestrator.statusOf(
                new MixedIntentOrchestrator.SubtaskOutcome("ORDER", false, "请提供", 1, "order_slot_gate")).equals("gated"));
        assertTrue(MixedIntentOrchestrator.statusOf(
                new MixedIntentOrchestrator.SubtaskOutcome("ORDER", false, "", 1, "empty_answer")).equals("empty"));
        assertTrue(MixedIntentOrchestrator.statusOf(
                new MixedIntentOrchestrator.SubtaskOutcome("ORDER", false, "", 0, "timeout_15s")).equals("timeout"));
        assertTrue(MixedIntentOrchestrator.statusOf(
                new MixedIntentOrchestrator.SubtaskOutcome("ORDER", false, "", 1, "IllegalStateException")).equals("error"));
    }
}
