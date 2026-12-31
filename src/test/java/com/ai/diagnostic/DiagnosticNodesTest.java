package com.ai.diagnostic;

import com.ai.dto.DiagnosticView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 展示层契约。只检验已有字段的归属，不构造模型、MCP 或数据库替身。 */
class DiagnosticNodesTest {
    private final ObjectMapper json = new ObjectMapper();

    /** 同批多项不能把某个缺失字段错误归给某一个工具，不能用用户提问拼出参数。 */
    @Test
    void batchRefusalIsLocalAndDoesNotInventValues() throws Exception {
        var view = new DiagnosticView();
        view.setQuestion("积分规则是什么");
        view.setDetail(json.readTree("""
                {"nodes":[
                {"seq":1,"type":"AGENT","attributes":{"model":"deepseek-flash"}},
                {"seq":2,"type":"CHOICE","name":"search_knowledge","parentSeq":1},
                {"seq":3,"type":"CHOICE","name":"dialogue_control","parentSeq":1},
                {"seq":4,"type":"VALIDATE","status":"FAILED","parentSeq":1,"note":"MISSING_INTENT"},
                {"seq":5,"type":"CHOICE","name":"search_knowledge","parentSeq":1},
                {"seq":6,"type":"VALIDATE","status":"FAILED","parentSeq":1,"note":"MISSING_INTENT"}]}
                """));
        DiagnosticNodes.describe(view);
        var failure = view.getDetail().at("/nodes/3");
        assertEquals("ai-cs-platform", failure.path("service").asText());
        assertEquals("deepseek-flash", failure.at("/inputs/模型").asText());
        assertTrue(failure.path("cause").asText().contains("_intent"));
        assertFalse(failure.path("impact").asText().contains("RAG"));
        assertFalse(failure.toString().contains(view.getQuestion()));
        assertTrue(view.getDetail().at("/nodes/5/impact").asText().contains("未执行知识检索"));
    }

    /** 零值、否定值、截断与输入缺失保持区别，不把其它分支的检索词填给本次 HTTP。 */
    @Test
    void retrievalUsesOnlyParentAndConfirmedEvidence() throws Exception {
        var view = new DiagnosticView();
        view.setDetail(json.readTree("""
                {"nodes":[{"seq":1,"type":"RAG","attributes":{"query":"积分规则","blockCount":0,"truncated":false}},
                {"seq":2,"type":"HTTP","status":"FAILED","note":"TIMEOUT","parentSeq":1},
                {"seq":3,"type":"HTTP","status":"FAILED","note":"AUTH","parentSeq":9,"attributes":{"httpStatus":403}},
                {"seq":4,"type":"RAG","status":"FAILED","note":"LOCAL_QUOTA"},
                {"seq":5,"type":"MODEL","status":"FAILED","note":"模型鉴权失败 (401)"}]}
                """));
        DiagnosticNodes.describe(view);
        var nodes = view.getDetail().path("nodes");
        assertEquals(0, nodes.at("/0/outputs/返回块数").intValue());
        assertTrue(nodes.at("/0/outputs/截断").isBoolean());
        assertEquals("积分规则", nodes.at("/1/inputs/检索词").asText());
        assertTrue(nodes.at("/1/cause").asText().contains("超时"));
        assertTrue(nodes.at("/2/inputs/检索词").isMissingNode());
        assertTrue(nodes.at("/2/cause").asText().contains("403"));
        assertTrue(nodes.at("/3/service").asText().contains("ai-cs-platform"));
        assertTrue(nodes.at("/4/cause").asText().contains("401"));
        assertTrue(DiagnosticFailure.cause("MCP", "RECEIPT_MISMATCH").contains("不一致"));
        assertFalse(DiagnosticFailure.cause("MODEL", "raw secret").contains("secret"));
    }
}
