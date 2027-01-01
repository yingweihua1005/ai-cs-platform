package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import reactor.core.publisher.Flux;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 使用实际策略与用户原句验证不可执行的请求，不伪造模型或业务工具响应。 */
class RoutePolicyTest {
    private final DomainCatalog catalog = new DomainCatalog(DomainTestConfig.load());

    /** AT-OUT-01：第 1208 轮的工具调用正文即使混在自然语言中也不能成为成功答复。 */
    @Test
    void rejectsToolMarkupInAnswerButAllowsPlainDiscussion() {
        var run = new RouteRun(1208, "昨天有一笔入账，今天相同金额又出现一笔冲正，这是不是扣了我两次？",
                null, null, false, new AiCsProperties.Agent(), catalog, () -> fail("不能执行正文里的调用"));
        String leaked = """

                <｜｜DSML｜｜ calls>
                <｜｜DSML｜｜ invoke name="dialogue_control">
                <｜｜DSML｜｜ parameter name="control" string="true">ASK</｜｜DSML｜｜ parameter>
                </｜｜DSML｜｜ invoke>
                </｜｜DSML｜｜ calls>
                """;
        assertEquals("DSML 是一种标记。", run.answer("DSML 是一种标记。"));
        for (String value : List.of(leaked, "请核实。<|DSML|invoke", "</｜DSML｜parameter>")) {
            assertThrows(IllegalStateException.class, () -> run.answer(value));
        }
    }

    /** AT-OUT-01：跨增量片段的调用必须使推理失败，正常片段不改写、不跨订阅累计。 */
    @Test
    void detectsSplitMarkupBeforeReasoningCompletes() {
        var split = Flux.<AgentEvent>just(new TextBlockDeltaEvent("r", "b", "<｜｜DS"),
                new TextBlockDeltaEvent("r", "b", "ML｜｜ calls>"));
        var failure = assertThrows(IllegalStateException.class, () -> RouteMiddleware.checkText(split, 256).blockLast());
        assertEquals(RouteRun.PROTOCOL_ERROR, failure.getMessage());
        var plain = new TextBlockDeltaEvent("r", "b", "核实流水");
        var stream = RouteMiddleware.checkText(Flux.just(plain), 4);
        assertSame(plain, stream.blockLast());
        assertSame(plain, stream.blockLast());
        assertThrows(IllegalStateException.class, () -> RouteMiddleware.checkText(Flux.just(plain), 3).blockLast());
    }

    /** AT-OUT-01：审批通过后禁止向无工具阶段注入决定下一步动作的提示。 */
    @Test
    void summaryDoesNotRequestAnotherAction() {
        var run = new RouteRun(1, "查订单", null, null, false, new AiCsProperties.Agent(), catalog,
                () -> assertNotNull(catalog));
        var intent = Map.of("domain", "ORDER", "action", "DETAIL", "relation", "NEW",
                "binding", "", "evidence", List.of("C1"), "exclude", List.of());
        var ask = new ToolUseBlock("ask", RouteTools.CONTROL,
                Map.of("control", "ASK", "question", "请提供订单号。", RouteTools.INTENT, intent));
        assertTrue(RouteMiddleware.instruction(run, RouteMiddleware.PROMPT).contains(RouteTools.CONTROL));
        // 本地控制无需外部能力，使用真实的动作校验切换到汇总阶段。
        run.approve(List.of(ask), null);
        String summary = RouteMiddleware.instruction(run, RouteMiddleware.PROMPT);
        assertFalse(summary.contains(RouteTools.CONTROL));
        assertFalse(summary.contains(RouteTools.INTENT));
        assertFalse(summary.isBlank());
    }

    /** AT-SEM-07：历史请求和回执必须一起隔离，历史问答及本轮汇总所需证据不能被裁掉。 */
    @Test
    void historicalToolProtocolDoesNotBecomeAnExampleForThisTurn() {
        var system = Msg.builder().role(MsgRole.SYSTEM).textContent(RouteMiddleware.PROMPT).build();
        var previous = Msg.builder().role(MsgRole.USER).textContent("查询下积分规则").build();
        var legacy = new ToolUseBlock("prior", RouteTools.KNOWLEDGE, Map.of("query", "查询下积分规则"));
        var request = Msg.builder().role(MsgRole.ASSISTANT).content(legacy).build();
        var result = Msg.builder().role(MsgRole.TOOL).content(
                new ToolResultBlock(legacy.getId(), legacy.getName(), List.of())).build();
        var reply = Msg.builder().role(MsgRole.ASSISTANT).textContent(RouteRun.CLARIFY).build();
        var current = Msg.builder().role(MsgRole.USER).textContent("积分规则是什么").build();
        var history = List.of(system, previous, request, result, reply, current);
        assertEquals(List.of(system, previous, reply, current), RouteMiddleware.modelMessages(history));
        // 用相同消息形状验证仅按轮次边界过滤，不依赖调用 ID、问题措辞或参数判定。
        var summary = List.of(system, previous, request, result, reply, current, request, result);
        assertEquals(List.of(system, previous, reply, current, request, result), RouteMiddleware.modelMessages(summary));
        assertEquals(List.of(system, request, result), RouteMiddleware.modelMessages(List.of(system, request, result)));
        // 中间件会在工具回执后加入长期记忆，不能把合成消息当作新的用户轮次。
        var reminder = Msg.builder().role(MsgRole.USER).textContent("长期记忆")
                .metadata(Map.of(Msg.METADATA_SYNTHETIC, true)).build();
        var enriched = List.of(current, request, result, reminder);
        assertEquals(enriched, RouteMiddleware.modelMessages(enriched));
        assertSame(request, history.get(2));
        assertSame(result, history.get(3));
        var missing = assertThrows(RouteDecision.RejectedException.class,
                () -> RouteDecision.parse(legacy.getInput().get(RouteTools.INTENT), catalog));
        assertEquals("MISSING_INTENT", missing.getMessage());
    }

    /** 知识证据仅对本轮有效。新一轮即使问题完全相同，也不可重复投递上次的检索包。 */
    @Test
    void repeatedQuestionDoesNotInheritPreviousKnowledgeResults() {
        var intent = Map.of("domain", "GENERAL", "action", "EXPLAIN", "relation", "NEW",
                "binding", "", "evidence", List.of("C1"), "exclude", List.of());
        var question = Msg.builder().role(MsgRole.USER).textContent("积分规则是什么").build();
        var call = new ToolUseBlock("policy", RouteTools.KNOWLEDGE,
                Map.of("query", question.getTextContent(), RouteTools.INTENT, intent));
        var request = Msg.builder().role(MsgRole.ASSISTANT).content(call).build();
        var result = Msg.builder().role(MsgRole.TOOL).content(
                new ToolResultBlock(call.getId(), call.getName(), List.of())).build();
        var current = List.of(question, request, result);
        assertEquals(current, RouteMiddleware.modelMessages(current));
        assertEquals(List.of(question, question),
                RouteMiddleware.modelMessages(List.of(question, request, result, question)));
    }

    /** 控制工具可能直接返回追问，V2 控制历史必须保留。拒绝时不把规则咨询引到个人查询。 */
    @Test
    void currentProtocolAndRejectionScopeStayIntact() {
        var intent = Map.of("domain", "ORDER", "action", "DETAIL", "relation", "NEW",
                "binding", "", "evidence", List.of("C1"), "exclude", List.of());
        var call = new ToolUseBlock("ask", RouteTools.CONTROL,
                Map.of("control", "ASK", "question", "请提供订单号。", RouteTools.INTENT, intent));
        var history = List.of(Msg.builder().role(MsgRole.ASSISTANT).content(call).build(),
                Msg.builder().role(MsgRole.TOOL).content(
                        ToolResultBlock.text("请提供订单号。").withIdAndName(call.getId(), call.getName())).build(),
                Msg.builder().role(MsgRole.USER).textContent("积分规则是什么").build());
        assertEquals(history, RouteMiddleware.modelMessages(history));
        for (boolean knowledgeOnly : List.of(true, false)) {
            var run = new RouteRun(1, "积分规则是什么", null, null, false,
                    new AiCsProperties.Agent(), catalog, () -> fail("拒绝后不可派发"));
            run.rejectBatch("MISSING_INTENT", knowledgeOnly);
            assertEquals("MISSING_INTENT", run.reason());
            assertEquals(knowledgeOnly ? "暂时无法核实相关政策或流程，请稍后再试。" : RouteRun.CLARIFY,
                    run.rejectionReply());
            assertEquals(run.rejectionReply(), run.answer(""));
            assertNull(run.snapshot(run.answer(""), 1));
        }
    }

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
