package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 使用实际策略与用户原句验证不可执行的请求，不伪造模型或业务工具响应。 */
class RoutePolicyTest {
    private final DomainCatalog catalog = new DomainCatalog(DomainTestConfig.load());
    /** @param input 当前句 @return 只使用项目默认编号配置的单轮证据 */
    private RouteEvidence evidence(String input) {
        return new RouteEvidence(input, catalog);
    }

    /** AT-SEM-01：同样的编号，换成否定、引用、咨询或其他领域词，也只生成位置索引。 */
    @Test
    void wordingCannotSelectOrSuppressCandidates() {
        for (String message : java.util.List.of("查订单 A100", "不要查订单 A100", "怎么查 A100", "他说“查 A100”",
                "取消订单 A100", "工单 A100", "A100 已经收到了谢谢", "A100 现在什么情况")) {
            var input = evidence(message);
            assertEquals(java.util.List.of("A100"), input.candidates("ORDER"));
            assertTrue(input.candidates("TICKET").isEmpty());
            assertEquals("A100", input.resolve("ORDER", "E1"));
            assertNull(input.resolve("TICKET", "E1"));
        }
        assertTrue(evidence("查 A1000000000000000000").candidates("ORDER").isEmpty());
    }

    /** AT-SEM-02：未提议工具时，业务词和编号不能将主模型的直接回复改写成澄清。 */
    @Test
    void directAnswerDoesNotDependOnBusinessWords() {
        var focus = new RouteSnapshot(2, "ORDER", null, 1L, Long.MAX_VALUE, 2, catalog.contract("ORDER"), "E1");
        for (String input : java.util.List.of("快递已经收到了，谢谢你。", "别查了", "工单号在哪儿看", "它呢")) {
            var run = new RouteRun(2, input, focus, "A100", false, new AiCsProperties.Agent(), catalog,
                    () -> fail("未提交动作不能派发"));
            assertEquals(java.util.List.of("F1"), run.bindings("ORDER"));
            assertEquals("DIRECT", run.reason());
            assertEquals("收到。", run.answer("收到。"));
            assertNull(run.snapshot("收到。", 2));
        }
    }

    /** AT-SEM-03：校验的是来源、位置和显式排除，不能在多次出现时借另一引用绕行。 */
    @Test
    void correctionsAreBoundToTheSelectedOccurrence() {
        var input = evidence("不是查 A100，我要查 C846，再说一次 A100");
        var decision = new RouteDecision("ORDER", RouteDecision.Action.DETAIL, RouteDecision.Relation.CORRECT,
                java.util.List.of("C2"), "E2", java.util.Set.of("E1"));
        assertTrue(input.validRefs(decision));
        assertEquals("E2", input.sourceRef(decision, "C846"));
        assertNull(input.sourceRef(decision, "A100"));
        assertEquals("C846", input.resolve("ORDER", "E2"));
        assertTrue(input.excluded(input.resolve("ORDER", "E3"), decision.exclude()));
        assertFalse(input.excluded("C846", decision.exclude()));
        assertFalse(input.supportsQuery("查 A100"));
        assertFalse(input.supportsQuery("不是查，我要查"));
        assertTrue(input.supportsQuery("再说一次"));
    }

    /** AT-IR-15、24：默认只信任项目配置的来源，来源不存在时禁止启动。 */
    @Test
    void defaultsRequireTrustedSource() {
        var routing = new AiCsProperties().getAgent().getRouting();
        assertEquals("main-mcp", catalog.require("ORDER").client());
        assertEquals(3, routing.getMaxSubtasks());
        assertFalse(routing.isSuspendReads());
        assertThrows(IllegalStateException.class, () -> new RouteTools(java.util.Map.of(), catalog, false));
    }

    /** AT-MA-01：同域对象不能共用编号引用，未获准时不得分派。 */
    @Test
    void restrictsBranchesToTheCurrentEvidence() {
        var run = new RouteRun(1, "查 A100 和 C846", null, null, false,
                new AiCsProperties.Agent(), catalog, () -> fail("没有提交动作，不应执行"));
        assertEquals(java.util.List.of("E1", "E2"), run.bindings("ORDER"));
        assertTrue(run.bindings("TICKET").isEmpty());
        assertThrows(RouteDecision.RejectedException.class, () -> run.branch("unknown", "ORDER"));
        assertThrows(RouteDecision.RejectedException.class, () -> catalog.require("GENERAL"));
        assertEquals("main", run.routedAgent());
    }

    /** AT-IR-05：没有紧邻追问授权时，裸号不能成为工具参数。 */
    @Test
    void standaloneIdentifierRequiresPendingReply() {
        var pending = new RouteSnapshot(2, "ORDER", "orderId", null, Long.MAX_VALUE, 0,
                catalog.contract("ORDER"), null);
        var agent = new AiCsProperties.Agent();
        var ignored = new RouteRun(2, "A100", pending, null, false, agent, catalog, () -> fail());
        assertTrue(ignored.targets("ORDER").isEmpty());
        var bound = new RouteRun(2, "A100", pending, null, true, agent, catalog, () -> fail());
        assertEquals(java.util.List.of("A100"), bound.targets("ORDER"));
        assertEquals(java.util.List.of("P1"), bound.bindings("ORDER"));
    }

    /** AT-IR-10/18/22：只能恢复未超期、版本匹配、字段互斥且类型正确的快照。 */
    @Test
    void invalidSnapshotsNeverAuthorizeContinuation() {
        var pending = new RouteSnapshot(2, "ORDER", "orderId", null, 100, 0, catalog.contract("ORDER"), null);
        var focus = new RouteSnapshot(2, "TICKET", null, 31L, 120, 3, catalog.contract("TICKET"), "E2");
        assertEquals(pending, RouteSnapshot.decode(pending.encode(), 99, catalog));
        assertEquals(focus, RouteSnapshot.decode(focus.encode(), 99, catalog));
        assertNull(RouteSnapshot.decode(null, 99, catalog));
        assertNull(RouteSnapshot.decode(pending.encode(), 100, catalog));
        assertNull(RouteSnapshot.decode(focus.encode().replace("E2", "E0"), 99, catalog));
        assertNull(RouteSnapshot.decode(focus.encode().replace("\"v\":2", "\"v\":1"), 99, catalog));
        assertNull(RouteSnapshot.decode(pending.encode().replace("orderId", "ticketNo"), 99, catalog));
        assertNull(RouteSnapshot.decode(pending.encode().replace("100", "\"100\""), 99, catalog));
        assertNull(RouteSnapshot.decode(pending.encode() + "{}", 99, catalog));
        assertNull(RouteSnapshot.decode(" ".repeat(8193), 99, catalog));
    }

    /** AT-IR-11/21：非法枚举、缺字段、额外身份和越界引用均须拒绝。 */
    @Test
    void intentSchemaRejectsUnknownValuesAndFields() {
        var data = new java.util.HashMap<String, Object>();
        data.put("domain", "TICKET");
        data.put("action", "DETAIL");
        data.put("relation", "SWITCH");
        data.put("binding", "");
        data.put("evidence", java.util.List.of("C2"));
        data.put("exclude", java.util.List.of("ORDER"));
        assertEquals("TICKET", RouteDecision.parse(data, catalog).domain());
        data.put("callerToken", "x");
        assertThrows(RouteDecision.RejectedException.class, () -> RouteDecision.parse(data, catalog));
        data.remove("callerToken");
        data.put("domain", 1);
        assertThrows(RouteDecision.RejectedException.class, () -> RouteDecision.parse(data, catalog));
        data.put("domain", "ORDER");
        data.put("binding", "E0");
        assertThrows(RouteDecision.RejectedException.class, () -> RouteDecision.parse(data, catalog));
        data.remove("binding");
        assertThrows(RouteDecision.RejectedException.class, () -> RouteDecision.parse(data, catalog));
    }
}
