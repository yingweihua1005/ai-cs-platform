package com.ai.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * R2 知识检索客户端的**真实 8083 集成验证**（tasks 6.4 的离线可跑部分）。
 *
 * <p>与 {@link KnowledgeUnitTest} 的分工：单测用桩覆盖解析顺序与失败分类（不需外部依赖），
 * 本类打真实 8083，验证「契约没漂移」——这是单测无法证明的部分。
 *
 * <p><b>前置</b>：8083 需在 127.0.0.1:8083 运行且 {@code cs-client} 凭证有效；
 * 不可达时本类**失败**而非跳过——依赖不可用必须暴露，不允许用 skip 掩盖。
 */
class KnowledgeClientIT {

    /** 真实 8083 地址与有效凭证（与 .env 待追加项一致）。 */
    private static final String BASE_URL = "http://127.0.0.1:8083";
    private static final String CLIENT_KEY = "cs-client";
    private static final String CLIENT_SECRET = "cs-secret-change-me";

    private static KnowledgeClient client(int timeoutMs) {
        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
        k.setEnabled(Boolean.TRUE);
        k.setBaseUrl(BASE_URL);
        k.setClientKey(CLIENT_KEY);
        k.setClientSecret(CLIENT_SECRET);
        k.setTopK(5);
        k.setBudget(4000);
        k.setTimeoutMs(timeoutMs);
        p.setKnowledge(k);
        KnowledgeClient c = new KnowledgeClient(p, new ObjectMapper());
        c.init();
        return c;
    }

    /** 真实检索「退货政策」：契约字段齐全、判定与证据块原样映射。 */
    @Test
    void realRetrievalReturnsTypedResult() {
        KnowledgePackResult r = client(15000).search("退货政策");
        assertNotNull(r.decision(), "decision 是契约必需字段");
        assertTrue(r.blockCount() >= 0);
        // blocks 与 blockCount 必须自洽：8083 用 blockCount 表达「送进 packed 的块数」
        assertEquals(r.blocks().size(), r.blockCount(),
                "blocks 数组长度必须等于 blockCount（契约漂移会破坏诊断口径）");
        // packed 非空时必须含 [n] 引用编号（模型作答要标注编号）
        if (!r.packed().isBlank()) {
            assertTrue(r.packed().contains("["), "packed 必须带 [n] 引用编号");
        }
        // citation 必须是正整数（实测 8083 返回数字而非字符串）
        for (KnowledgePackResult.Block b : r.blocks()) {
            assertTrue(b.citation() >= 1, "citation 必须从 1 起编号");
            assertFalse(b.documentId().isBlank(), "documentId 缺失会让诊断无法定位文档");
        }
        // 计时与预算字段：8083 侧夹取后的实际生效值
        assertTrue(r.topK() >= 1 && r.topK() <= 10, "8083 夹取 topK 到 [1,10]");
        assertTrue(r.elapsedMs() >= 0);
    }

    /** 真实检索无依据问题：8083 正常返回 ESCALATE，不是失败。 */
    @Test
    void unrelatedQueryGetsEscalateNotFailure() {
        KnowledgePackResult r = client(15000).search("今天天气怎么样");
        // 无论判定是 ESCALATE 还是 ANSWER_FROM_EVIDENCE，都必须是「成功拿到判定」
        assertNotNull(r.decision());
        assertTrue(r.decision().equals("ESCALATE") || r.decision().equals("ANSWER_FROM_EVIDENCE")
                        || r.decision().equals("BLOCKED_BY_POLICY"),
                "decision 必须是三个已知枚举之一，实际=" + r.decision());
    }

    /** 错误凭证必须归 AUTH 且不重试（重试 401 只会拖慢本轮并刷日志）。 */
    @Test
    void wrongSecretMapsToAuth() {
        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
        k.setEnabled(Boolean.TRUE);
        k.setBaseUrl(BASE_URL);
        k.setClientKey(CLIENT_KEY);
        k.setClientSecret("definitely-wrong-secret");
        k.setTopK(5);
        k.setBudget(4000);
        k.setTimeoutMs(8000);
        p.setKnowledge(k);
        KnowledgeClient c = new KnowledgeClient(p, new ObjectMapper());
        c.init();

        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> c.search("退货政策"));
        assertEquals(KnowledgeUnavailableException.Reason.AUTH, ex.getReason());
        // 异常消息不得含响应体原文与凭证
        assertFalse(ex.getMessage().contains("definitely-wrong-secret"));
    }

    /** 8083 不可达必须归 CONNECT（不是超时、不是空命中）。 */
    @Test
    void unreachableHostMapsToConnect() {
        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
        k.setEnabled(Boolean.TRUE);
        // 保留端口 1：本机不会有服务监听，连接立即被拒
        k.setBaseUrl("http://127.0.0.1:1");
        k.setClientKey(CLIENT_KEY);
        k.setClientSecret(CLIENT_SECRET);
        k.setTopK(5);
        k.setBudget(4000);
        k.setTimeoutMs(3000);
        p.setKnowledge(k);
        KnowledgeClient c = new KnowledgeClient(p, new ObjectMapper());
        c.init();

        KnowledgeUnavailableException ex = assertThrows(KnowledgeUnavailableException.class,
                () -> c.search("退货政策"));
        assertEquals(KnowledgeUnavailableException.Reason.CONNECT, ex.getReason());
    }

    /** 启动探活：无副作用端点必须通过；错误凭证必须失败（不静默以凭证无效模式运行）。 */
    @Test
    void probePassesWithValidCredentialsAndFailsWithWrongOnes() {
        client(8000).probe();

        AiCsProperties p = new AiCsProperties();
        AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
        k.setEnabled(Boolean.TRUE);
        k.setBaseUrl(BASE_URL);
        k.setClientKey(CLIENT_KEY);
        k.setClientSecret("definitely-wrong-secret");
        k.setTimeoutMs(5000);
        p.setKnowledge(k);
        KnowledgeClient bad = new KnowledgeClient(p, new ObjectMapper());
        bad.init();

        IllegalStateException ex = assertThrows(IllegalStateException.class, bad::probe);
        assertFalse(ex.getMessage().contains("definitely-wrong-secret"),
                "探活失败消息不得含密钥");
        // 探活失败消息必须留住运维线索（2026-12-31 修复的缺陷：早期实现把鉴权异常
        // 写在 try 块内被 catch(Exception) 吞掉重试，最终只打异常类名，线索全丢）
        assertTrue(ex.getMessage().contains("KB_CS_SECRET"),
                "鉴权失败必须点明要核对哪个键，实际：" + ex.getMessage());
    }

    // ───────────────────────── tasks 6.7：无 Query 改写取证 ─────────────────────────

    /**
     * D2 取证：客户端送出的 {@code query} 与入参<b>逐字符相同</b>，且请求体不含任何
     * 与改写/扩展/重写相关的字段。
     *
     * <p><b>为什么必须用桩服务而不是真实 8083</b>：取证要看的是「平台发出去的字节」，
     * 真实 8083 的请求体不会被观测到（除非抓包）。这里起一个只记录请求体的本地桩，
     * 让<b>真实的 {@link KnowledgeClient} 代码路径</b>去打它——比手写 curl 更可信，
     * 因为走的是生产同一条构造链。
     *
     * <p>用例刻意选了三类容易诱发「平台自作聪明改写」的输入：口语化提问、
     * 带标点与空格的自然语言、含全角字符的混合串。任何同义词扩展、关键词抽取、
     * 去停用词、繁简转换都会让断言变红。
     */
    @Test
    void queryIsForwardedVerbatimWithNoRewriteFields() throws Exception {
        List<String> captured = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/integration/context/pack", exchange -> {
            captured.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = ("{\"code\":0,\"data\":{\"query\":\"x\",\"budget\":4000,"
                    + "\"answerable\":true,\"decision\":\"ANSWER_FROM_EVIDENCE\","
                    + "\"confidence\":\"HIGH\",\"guidance\":\"g\",\"packed\":\"[1] 证据\","
                    + "\"blocks\":[],\"conflicts\":[],\"totalChars\":2,\"truncated\":false,"
                    + "\"blockCount\":0,\"droppedBlocks\":0,\"candidateCount\":0,"
                    + "\"filteredCount\":0,\"elapsedMs\":1,\"topK\":5}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            AiCsProperties p = new AiCsProperties();
            AiCsProperties.Knowledge k = new AiCsProperties.Knowledge();
            k.setEnabled(Boolean.TRUE);
            k.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            k.setClientKey(CLIENT_KEY);
            k.setClientSecret(CLIENT_SECRET);
            k.setTopK(5);
            k.setBudget(4000);
            k.setTimeoutMs(5000);
            p.setKnowledge(k);
            KnowledgeClient c = new KnowledgeClient(p, new ObjectMapper());
            c.init();

            // 三类输入：口语化 / 带标点空格 / 全角混合
            List<String> queries = List.of(
                    "退货政策到底怎么规定的啊？",
                    "我想问一下，7 天无理由退货，需要满足什么条件？",
                    "退款　时效（全角空格）是多少天");
            for (String q : queries) {
                c.search(q);
            }

            assertEquals(queries.size(), captured.size(), "每次检索必须各打一次请求");
            for (int i = 0; i < queries.size(); i++) {
                ObjectNode root = (ObjectNode) new ObjectMapper().readTree(captured.get(i));
                // 判据一：query 逐字符原样（含标点、空格、全角字符）
                assertEquals(queries.get(i), root.path("query").asText(),
                        "query 必须逐字符原样送 8083（平台不做任何改写，D2）");
                // 判据二：请求体只有 query/topK/budget（kb 未配置时不得出现）
                assertEquals(3, root.size(),
                        "请求体只应含 query/topK/budget 三个字段，实际：" + captured.get(i));
                // 判据三：任何改写/扩展相关字段一个都不能有
                for (String forbidden : List.of("rewrite", "rewrittenQuery", "expandedQuery",
                        "keywords", "terms", "synonyms", "filter", "stopwords")) {
                    assertFalse(root.has(forbidden),
                            "请求体不得含改写相关字段 " + forbidden + "：" + captured.get(i));
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
