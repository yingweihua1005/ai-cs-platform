package com.ai.diagnostic;

import com.ai.config.DiagnosticSettings;
import com.ai.entity.Turn;
import com.ai.knowledge.KnowledgePackResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证采集器的不变量，不替代真实模型或数据库链路。
 * @author ai-cs-platform
 */
class TurnTraceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final DiagnosticSettings limits = new DiagnosticSettings();

    private TurnTrace trace(long id) {
        Turn turn = new Turn();
        turn.setId(id);
        turn.setUserMessage("查询 13800138000 的订单");
        return new TurnTrace(turn, System.nanoTime(), limits, new SimpleMeterRegistry());
    }

    @Test
    void AT_EV_10_distillationHasIndependentRootAndExecution() throws Exception {
        var session = new com.ai.entity.Session();
        session.setId(42L);
        session.setTenantId(1L);
        session.setUserId("demo");
        var trace = TurnTrace.distillation(session, limits, new SimpleMeterRegistry());
        try (var scope = trace.root().enter()) {
            TurnTrace.current().child("MEMORY_DB", "保存条目").attr("memoryId", 57).finish("OK", "已写入");
        }
        var data = json.readTree(trace.sealSession("OK", "已提交"));
        assertEquals("DISTILL", data.at("/nodes/0/type").asText());
        assertEquals(57, data.at("/nodes/1/attributes/memoryId").asInt());
        assertEquals(1, data.at("/nodes/1/parentSeq").asInt());
        assertNotNull(trace.generation());
        assertNull(TurnTrace.current().trace());
    }

    @Test
    void AT_EV_11_filterBeforeScanning() {
        var cfg = new com.ai.config.AiCsProperties.Distillation();
        assertTrue(cfg.includes(5, 1L, "7"));
        cfg.setMinSessionId(10L);
        cfg.setAccount("1:7");
        assertFalse(cfg.includes(9, 1L, "7"));
        assertFalse(cfg.includes(10, 2L, "7"));
        assertFalse(cfg.includes(10, 1L, "8"));
        assertTrue(cfg.includes(10, 1L, "7"));
    }

    @Test
    void AT_EV_12_relevanceRetainsFractionsAndOrigin() throws Exception {
        var t = trace(9);
        t.root().child("MEMORY_INJECT", "记忆").attr("sourceTurn", 10L)
                .attr("score", 0.8817).attr("minScore", 0.84).finish("OK", "已注入");
        var attrs = json.readTree(t.seal("SUCCEEDED", "").json()).at("/nodes/1/attributes");
        assertEquals(10, attrs.path("sourceTurn").intValue());
        assertEquals(0.8817, attrs.path("score").doubleValue());
        assertEquals(0.84, attrs.path("minScore").doubleValue());
    }

    @Test
    void AT_TR_03_intervalsDoNotDoubleCount() {
        assertArrayEquals(new long[]{900, 1400},
                TurnTrace.intervals(List.of(new long[]{300, 900}, new long[]{0, 800})));
    }

    @Test
    void AT_TR_02_scopeRestoresAfterFailure() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = trace(1);
            var second = trace(2);
            executor.submit(() -> {
                try (var scope = first.root().enter()) {
                    assertThrows(IllegalStateException.class, () -> {
                        try (var nested = second.root().enter()) {
                            assertSame(second, TurnTrace.current().trace());
                            throw new IllegalStateException();
                        }
                    });
                    assertSame(first, TurnTrace.current().trace());
                }
            }).get();
            assertNull(executor.submit(() -> TurnTrace.current().trace()).get());
        }
    }

    @Test
    void AT_TR_04_firstNonBlankTextOnly() throws Exception {
        var trace = trace(1);
        trace.first("firstModelTextMs", " ");
        var result = json.readTree(trace.seal("FAILED", "").json());
        assertFalse(result.has("firstModelTextMs"));
        assertFalse(result.has("usage"));
    }

    @Test
    void AT_TR_10_utf8BudgetAndConcurrentFreeze() throws Exception {
        limits.setBytes(2048);
        TurnTrace trace = trace(1);
        IntStream.range(0, 500).parallel().forEach(i -> trace.root().branch("SUBTASK", "并行", "b" + i)
                .attr("query", "长文本".repeat(100)).finish("OK", "完成"));
        var snapshot = trace.seal("SUCCEEDED", "");
        assertTrue(snapshot.json().getBytes(StandardCharsets.UTF_8).length <= limits.getBytes());
        var doc = json.readTree(snapshot.json());
        assertEquals("PARTIAL", doc.path("completeness").asText());
        assertEquals("TURN", doc.path("nodes").get(0).path("type").asText());
        assertThrows(IllegalStateException.class, () -> trace.seal("FAILED", ""));
        assertFalse(snapshot.question().contains("13800138000"));
    }

    @Test
    void AT_TR_05_lateBranchCannotRewrite() throws Exception {
        var trace = trace(1);
        var branch = trace.root().child("SUBTASK", "执行中");
        var saved = trace.seal("SUCCEEDED", "");
        branch.finish("OK", "迟到");
        assertEquals("INCOMPLETE", json.readTree(saved.json()).at("/nodes/1/status").asText());
    }

    /** 专员的 SDK 调用号由各次推理独立产生，即使同号也不得覆盖其他分支的关联。 */
    @Test
    void AT_EV_05_identicalCallIdsAcrossBranches() throws Exception {
        var trace = trace(1);
        var first = trace.root().branch("AGENT", "专员", "task-1");
        var second = trace.root().branch("AGENT", "专员", "task-2");
        var left = first.child("CHOICE", "查询");
        var right = second.child("CHOICE", "查询");
        left.selected("opaqueMarker");
        right.selected("opaqueMarker");
        second.child("MCP", "查询").linkCall("opaqueMarker");
        first.child("MCP", "查询").linkCall("opaqueMarker");
        var data = json.readTree(trace.seal("SUCCEEDED", "").json());
        assertEquals("task-1", data.at("/nodes/1/branchId").textValue());
        assertEquals(right.seq(), data.at("/nodes/5/attributes/choiceSeq").intValue());
        assertEquals(left.seq(), data.at("/nodes/6/attributes/choiceSeq").intValue());
        assertFalse(data.toString().contains("opaqueMarker"));
    }

    /** 直调中间层只把已批准的相同调用号传给自身的远端子节点。 */
    @Test
    void AT_EV_05_directToolPassesOnlyItsChoice() throws Exception {
        var trace = trace(1);
        var selected = trace.root().child("CHOICE", "查询");
        selected.selected("first");
        var tool = trace.root().branch("TOOL", "查询", "task-1");
        tool.linkCall("first");
        tool.child("MCP", "查询").linkCall("first");
        tool.child("MCP", "查询").linkCall("different");
        var data = json.readTree(trace.seal("SUCCEEDED", "").json());
        assertEquals(selected.seq(), data.at("/nodes/3/attributes/choiceSeq").intValue());
        assertTrue(data.at("/nodes/4/attributes/choiceSeq").isMissingNode());
    }

    @Test
    void AT_EV_08_ambiguousAndMissingReferences() throws Exception {
        TurnTrace trace = trace(1);
        for (int i = 0; i < 2; i++) {
            var block = new KnowledgePackResult.Block(1, null, "doc"+i, "chunk"+i,
                    null, null, 1, 0, 0, "不得保存原文", null);
            var retrieval = trace.root().child("RAG", "检索");
            retrieval.blocks(List.of(block));
            retrieval.finish("OK", "已返回");
        }
        var saved = trace.seal("SUCCEEDED", "[1] [9] \u0060[3]\u0060");
        var refs = json.readTree(saved.json()).get("references");
        assertEquals(2, refs.size());
        assertEquals("AMBIGUOUS", refs.get(0).path("state").asText());
        assertEquals("MISSING", refs.get(1).path("state").asText());
        assertFalse(saved.json().contains("不得保存原文"));
    }

    @Test
    void AT_DQ_06_credentialAndMarkupAreDiscarded() {
        assertFalse(SafeSummary.of("{\"password\":\"should-not-survive").contains("should-not-survive"));
        assertFalse(SafeSummary.of("<svg onload=alert(1)>").contains("<"));
        assertFalse(SafeSummary.of("Bearer private").contains("private"));
    }

    /** SDK 会再次编码工具字符串，只有匹配调用号与完整输出的推理才可标记可见。 */
    @Test
    void AT_EV_06_matchSdkEncodedResultAndCall() throws Exception {
        var trace = trace(1);
        var rag = trace.root().child("RAG", "检索");
        rag.linkCall("current");
        rag.blocks(List.of(new KnowledgePackResult.Block(1, null, "doc", "chunk", null, null,
                1, 0, 0, "正文", null)));
        String text = "编号 [1]\n正文\n";
        rag.returned(text, "正文");
        rag.finish("OK", "返回");
        var converted = new io.agentscope.core.tool.DefaultToolResultConverter().convert(text, String.class);
        var output = ((io.agentscope.core.message.TextBlock)converted.getOutput().getFirst()).getText();
        trace.visible("previous", output, 2);
        org.junit.jupiter.api.Assertions.assertNull(trace.evidence());
        trace.visible("current", output, 3);
        assertEquals("正文", trace.evidence());
        trace.visible("previous", output, 4);
        trace.visible("current", output + "changed", 5);
        var snapshot = trace.seal("SUCCEEDED", "[1]");
        var block = json.readTree(snapshot.json()).at("/nodes/1/attributes/blocks/0");
        assertEquals("CONFIRMED", block.path("modelVisible").asText());
        assertEquals(3, block.path("modelSeq").asInt());
        assertFalse(snapshot.json().contains("正文"));
    }
}
