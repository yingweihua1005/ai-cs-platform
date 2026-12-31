package com.ai.agent.intent.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 通过真实本机 HTTP 入口和隔离库核对分支时间线。需要开启诊断，并显式提供测试账户令牌和
 * 同一账户有权限的订单及工单编号。不记录原文、对象编号、答复或访问凭据。
 * @author ai-cs-platform
 */
class DomainOrchestrationIT {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** AT-MA-01：既要有两个领域子 Agent，也要有两组独立推理，不能将两个并发工具错计成两个 Agent。 */
    @Test
    void twoSpecialistsOverlapBeforeMainSynthesis() throws Exception {
        var result = submit("请委派订单领域子 Agent 分析订单 " + required("ORDER") + " 的物流情况，另请工单领域子 Agent 分析投诉工单 "
                + required("TICKET") + " 的处理进度和下一步");
        assertEquals("orchestrator", result.agent());
        assertEquals(6, result.calls());
        assertFalse(result.snapshot());
        Map<String, JsonNode> agents = new HashMap<>();
        int remote = 0;
        int reasoning = 0;
        for (var node : result.nodes()) {
            String role = node.path("name").asText();
            if ("AGENT".equals(node.path("type").asText()) && role.endsWith("-agent")) {
                assertEquals("OK", node.path("status").asText());
                agents.put(role, node);
            }
            if ("MCP".equals(node.path("type").asText())) {
                assertEquals("OK", node.path("status").asText());
                remote++;
            }
            if ("MODEL".equals(node.path("type").asText())) {
                reasoning++;
            }
        }
        assertEquals(2, remote);
        assertEquals(6, reasoning);
        assertEquals(java.util.Set.of("order-agent", "ticket-agent"), agents.keySet());
        long laterStart = 0;
        long earlierEnd = Long.MAX_VALUE;
        for (var agent : agents.values()) {
            long start = agent.required("startOffsetMs").asLong();
            laterStart = Math.max(laterStart, start);
            earlierEnd = Math.min(earlierEnd, start + agent.required("elapsedMs").asLong());
        }
        assertTrue(laterStart < earlierEnd, "两个领域子 Agent 没有并行执行");
    }

    /** AT-HYBRID-01：并行直调不启动领域子 Agent。 */
    @Test
    void simpleBatchOnlyCallsTools() throws Exception {
        var result = submit("查订单 " + required("ORDER") + " 的物流，顺便查投诉工单 "
                + required("TICKET") + " 的处理进度");
        assertEquals("main", result.agent());
        assertBatch(result, 0);
    }

    /** AT-HYBRID-02：同一批次可以只有一个委派，另一个独立详情直接读取。 */
    @Test
    void directAndDelegatedInOneBatch() throws Exception {
        var result = submit("直接查订单 " + required("ORDER") + " 的状态，请委派工单领域子 Agent 分析工单 "
                + required("TICKET") + " 的处理进度和下一步");
        assertEquals("orchestrator", result.agent());
        assertBatch(result, 1);
    }

    /** 统计实际 MCP 和模型事件，避免把并行工具误计为多 Agent。 */
    private void assertBatch(Result result, int expectedChildren) {
        int children = 0;
        int reads = 0;
        int models = 0;
        for (var node : result.nodes()) {
            String type = node.path("type").asText();
            if ("AGENT".equals(type) && node.path("name").asText().endsWith("-agent")) {
                children++;
            }
            if ("MCP".equals(type)) {
                assertEquals("OK", node.path("status").asText());
                reads++;
            }
            if ("MODEL".equals(type)) {
                models++;
            }
        }
        assertEquals(2, reads);
        assertEquals(expectedChildren, children);
        assertEquals(2 + 2 * expectedChildren, result.calls());
        assertEquals(result.calls(), models);
        assertFalse(result.snapshot());
    }

    /** AT-MA-02：原始否定反例只问工单号，没有订单分支和额外分类调用。 */
    @Test
    void exclusionOnlyAsksForTicketNumber() throws Exception {
        var result = submit("我不想查订单，我想查投诉工单。");
        assertEquals("TICKET", result.intent());
        assertEquals("main", result.agent());
        assertEquals(1, result.calls());
        assertTrue(result.snapshot());
        assertEquals("ticketNo", result.waitingFor());
        for (var node : result.nodes()) {
            assertNotEquals("MCP", node.path("type").asText());
            assertFalse(node.path("name").asText().endsWith("-agent"));
        }
    }

    /** AT-SEM-02：真实语义决策直接致谢，路由层没有擅自追加澄清。 */
    @Test
    void businessWordInThanksDoesNotTriggerClarification() throws Exception {
        var result = submit("快递已经收到了，谢谢你。");
        assertEquals("DIRECT", result.reason());
        assertEquals("NORMAL", result.answerType());
        assertEquals(1, result.calls());
        assertFalse(result.snapshot());
        assertTrue(result.directReply());
        for (var node : result.nodes()) {
            assertNotEquals("MCP", node.path("type").asText());
        }
    }

    /** AT-SEM-01：同一真实编号只在明确查询时发往远端。 */
    @Test
    void excludedObjectWithNumberIsNotRead() throws Exception {
        var result = submit("我不想查订单 " + required("ORDER") + "，我只想查投诉工单 " + required("TICKET"));
        assertEquals("main", result.agent());
        assertEquals(2, result.calls());
        int reads = 0;
        for (var node : result.nodes()) {
            assertNotEquals("order-agent", node.path("name").asText());
            if ("MCP".equals(node.path("type").asText())) {
                reads++;
                assertEquals("OK", node.path("status").asText());
            }
        }
        assertEquals(1, reads);
    }

    /** AT-SEM-03：两个同域编号，只有实际选中的第二项能够成为焦点。 */
    @Test
    void correctionStoresSelectedSourcePosition() throws Exception {
        var result = submit("不是查 A100，我要查订单 " + required("ORDER"));
        assertEquals("main", result.agent());
        assertEquals(2, result.calls());
        assertEquals("E2", result.originRef());
    }

    /** 提交后按本次唯一键读取，不读取其他会话内容。诊断异步落库有独立等待窗口。 */
    private Result submit(String message) throws Exception {
        String url = required("BASE_URL");
        assertTrue(url.matches("http://127[.]0[.]0[.]1:[0-9]+"));
        String key = UUID.randomUUID().toString();
        var body = JSON.writeValueAsString(Map.of("message", message, "idempotencyKey", key));
        var request = HttpRequest.newBuilder(URI.create(url + "/api/turns"))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + required("TOKEN"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        long id;
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            id = JSON.readTree(response.body()).path("data").path("turnId").asLong();
            assertTrue(id > 0, "测试请求未被受理");
        }
        String sql = """
                SELECT t.status,t.routed_agent,t.intent,t.model_calls,t.route_snapshot IS NOT NULL,
                       JSON_UNQUOTE(JSON_EXTRACT(t.route_snapshot,'$.waitingFor')),
                       JSON_EXTRACT(d.detail_json,'$.nodes'),
                       JSON_UNQUOTE(JSON_EXTRACT(d.detail_json,'$.routeV2.reason')),
                       JSON_UNQUOTE(JSON_EXTRACT(t.route_snapshot,'$.originRef')),
                       (CHAR_LENGTH(t.answer)>0 AND t.answer<>?),
                       JSON_UNQUOTE(JSON_EXTRACT(d.detail_json,'$.answerType'))
                FROM turn t JOIN turn_diagnostic d ON d.turn_id=t.id
                WHERE t.id=? AND t.idempotency_key=?
                """;
        try (var connection = DriverManager.getConnection(required("DB_URL"), required("DB_USER"),
                required("DB_PASSWORD")); var query = connection.prepareStatement(sql)) {
            connection.setAutoCommit(true);
            query.setString(1, RouteRun.CLARIFY);
            query.setLong(2, id);
            query.setString(3, key);
            long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            do {
                try (var row = query.executeQuery()) {
                    if (row.next() && row.getString(7) != null) {
                        assertEquals("SUCCEEDED", row.getString(1));
                        return new Result(row.getString(2), row.getString(3), row.getInt(4),
                                row.getBoolean(5), row.getString(6), JSON.readTree(row.getString(7)),
                                row.getString(8), row.getString(9), row.getBoolean(10), row.getString(11));
                    }
                }
                Thread.sleep(250);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("未收到终态诊断，请确认使用隔离库并开启诊断");
    }

    /** @return 真实验证环境的必填参数，缺失即失败。 */
    private String required(String key) {
        String value = System.getenv("AICS_IT_" + key);
        assertNotNull(value, "缺少 AICS_IT_" + key);
        return value;
    }

    private record Result(String agent, String intent, int calls, boolean snapshot,
                          String waitingFor, JsonNode nodes, String reason, String originRef, boolean directReply,
                          String answerType) {
    }
}
