package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import com.ai.config.McpToolkitConfig;
import com.ai.tool.McpToolRegistrar;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AT-IR-05/11/13/17/21。显式执行的真实测试端点集成测试，沿用 McpRegistrationIT 的用户 6。
 * 名下订单仅用于准备输入，不记录编号、工具原文和签名。列表、统计和通用读取另验。
 */
class RouteMcpIT {

    /** AT-READ-01/02/03。未带编号时可调用列表、统计和普通只读工具，不能捎带身份或抬升为详情。 */
    @Test
    void discoveredReadsWithoutObjectEvidence() {
        var properties = DomainTestConfig.load();
        var catalog = new DomainCatalog(properties);
        var client = new AiCsProperties.Mcp.Client();
        client.setId(catalog.require("ORDER").client());
        client.setBaseUrl(System.getenv("AICS_MCP_BASE_URL"));
        client.setCallerSecret(System.getenv("AICS_MCP_CALLER_SECRET"));
        assertTrue(client.getBaseUrl().startsWith("http://127.0.0.1:"));
        properties.getMcp().setClients(List.of(client));
        try (var registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            var registrar = new McpToolRegistrar(registry);
            var tools = registrar.routeTools(catalog, false);
            var kit = new Toolkit();
            registrar.registerAll(kit);
            var ctx = RuntimeContext.builder().userId("1:6").sessionId("reads").build();
            ctx.put("turnId", "reads");
            var prefix = client.toolPrefix();
            var agent = properties.getAgent();
            java.util.function.Supplier<RouteRun> fresh = () -> new RouteRun(1, "我的订单列表和总数", null,
                    null, false, agent, catalog, () -> assertNotNull(ctx.getUserId()));
            var visible = tools.visible(kit.getToolSchemas(), false, fresh.get());
            var names = visible.stream().map(t -> t.getName()).toList();
            assertTrue(names.contains(prefix + "list_orders"));
            assertTrue(names.contains(prefix + "list_tickets"));
            assertTrue(names.contains(prefix + "count_orders"));
            assertTrue(names.contains(prefix + "get_weather_forecast"));
            assertFalse(names.contains(prefix + "get_order"));
            assertTrue(tools.visible(kit.getToolSchemas(), true, fresh.get()).isEmpty());
            for (var t : visible) {
                var fields = (Map<?, ?>) t.getParameters().get("properties");
                assertFalse(fields.containsKey("callerToken") || fields.containsKey("traceId"));
            }
            var excluded = new RouteRun(2, "不要查 A100，列出其他记录", null, null, false, agent,
                    catalog, () -> assertNotNull(ctx.getUserId()));
            var listIntent = Map.of("domain", "ORDER", "action", "LIST", "relation", "NEW",
                    "binding", "", "evidence", List.of("C2"), "exclude", List.of("E1"));
            var unfiltered = new ToolUseBlock("list", prefix + "list_orders", Map.of("_intent", listIntent));
            assertThrows(RouteDecision.RejectedException.class, () -> excluded.approve(List.of(unfiltered), tools));
            for (String action : List.of("LIST", "COUNT", "READ")) {
                boolean general = "READ".equals(action);
                String domain = general ? "GENERAL" : "ORDER";
                String name = prefix + (general ? "sum_amounts" : "LIST".equals(action) ? "list_orders" : "count_orders");
                var intent = Map.of("domain", domain, "action", action, "relation", "NEW",
                        "binding", "", "evidence", List.of("C1"), "exclude", List.of());
                Map<String, Object> args = general ? Map.of("_intent", intent, "a", 7, "b", 8) : Map.of("_intent", intent);
                var call = new ToolUseBlock("read", name, args);
                verifyRejections(fresh, tools, agent, call, action, domain);
                var run = fresh.get();
                var clean = run.approve(List.of(call), tools).getFirst();
                assertFalse(clean.getInput().containsKey("_intent"));
                var scope = run.openBranch("read", domain, name, tools, () -> assertTrue(run.finalPass()));
                var param = approvedParam(run, scope, ctx, clean);
                var tampered = ToolCallParam.builder(param).input(Map.of("userId", "99")).build();
                assertThrows(RouteDecision.RejectedException.class, () -> scope.beforeRemote(name, tampered));
                var result = kit.getTool(name).callAsync(param).block();
                assertNotNull(result);
                assertNotEquals(ToolResultState.ERROR, result.getState());
                String body = ((TextBlock) result.getOutput().getFirst()).getText();
                assertTrue(body.contains(general ? "15.0" : "LIST".equals(action) ? "orderNo" : "total"));
                assertFalse(body.contains("recipient") || body.contains("destination"));
                assertThrows(RouteDecision.RejectedException.class, () -> scope.beforeRemote(name, param));
                scope.finish();
                run.report("read", null);
                run.result(new io.agentscope.core.event.ToolResultEndEvent("run", "read", name, ToolResultState.SUCCESS));
                assertEquals("ACCEPTED", run.reason());
                assertNull(run.snapshot("", 1L));
            }
        }
    }

    /** AT-READ-02：错误动作、排除、伪造身份、同参重放和停派都应在 SDK 调度前拒绝。 */
    private void verifyRejections(java.util.function.Supplier<RouteRun> fresh, RouteTools tools,
                                  AiCsProperties.Agent agent, ToolUseBlock call, String action, String domain) {
        String name = call.getName();
        var intent = (Map<?, ?>) call.getInput().get("_intent");
        if (!"READ".equals(action)) {
            var mismatch = new java.util.HashMap<String, Object>();
            intent.forEach((key, value) -> mismatch.put(key.toString(), value));
            mismatch.put("action", "DETAIL");
            var wrong = new ToolUseBlock("wrong", name, Map.of("_intent", mismatch));
            assertThrows(RouteDecision.RejectedException.class, () -> fresh.get().approve(List.of(wrong), tools));
            mismatch.put("action", action);
            mismatch.put("exclude", List.of(domain));
            var denied = new ToolUseBlock("denied", name, Map.of("_intent", mismatch));
            assertThrows(RouteDecision.RejectedException.class, () -> fresh.get().approve(List.of(denied), tools));
        }
        var forged = new ToolUseBlock("x", name, Map.of("_intent", intent, "callerToken", "invalid"));
        assertThrows(RouteDecision.RejectedException.class, () -> fresh.get().approve(List.of(forged), tools));
        // 即使多参数顺序不同，业务调用也只能发出一次。
        var reversed = new java.util.LinkedHashMap<String, Object>();
        var keys = new java.util.ArrayList<>(call.getInput().keySet());
        keys.reversed().forEach(key -> reversed.put(key, call.getInput().get(key)));
        var other = new ToolUseBlock("other", name, reversed);
        assertThrows(RouteDecision.RejectedException.class, () -> fresh.get().approve(List.of(call, other), tools));
        agent.getRouting().setSuspendReads(true);
        assertThrows(RouteDecision.RejectedException.class, () -> fresh.get().approve(List.of(call), tools));
        agent.getRouting().setSuspendReads(false);
    }

    /** 验证真实发现、校验前拒绝、剥离后参数、签名及服务端业务回执。 */
    @Test
    void registeredReadOnlyDetailIsBoundToTheApprovedObject() {
        var properties = DomainTestConfig.load();
        var catalog = new DomainCatalog(properties);
        var client = new AiCsProperties.Mcp.Client();
        client.setId(catalog.require("ORDER").client());
        client.setBaseUrl(System.getenv("AICS_MCP_BASE_URL"));
        client.setCallerSecret(System.getenv("AICS_MCP_CALLER_SECRET"));
        assertNotNull(client.getCallerSecret());
        assertTrue(client.getBaseUrl().startsWith("http://127.0.0.1:"));
        properties.getMcp().setClients(List.of(client));
        try (var registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            var registrar = new McpToolRegistrar(registry);
            var tools = registrar.routeTools(catalog, false);
            Toolkit kit = new Toolkit();
            registrar.registerAll(kit);
            kit.registerAgentTool(new RouteTools.Control());
            var missing = DomainTestConfig.load();
            missing.getAgent().getDomains().get("order").setClient("missing");
            assertThrows(IllegalStateException.class, () -> registrar.routeTools(new DomainCatalog(missing), false));
            RuntimeContext ctx = RuntimeContext.builder().userId("1:6").sessionId("ir-it").build();
            ctx.put("turnId", "ir-it");
            var list = kit.getTool(client.toolPrefix() + "list_orders").callAsync(ToolCallParam.builder()
                    .runtimeContext(ctx).input(Map.of()).build()).block();
            assertNotNull(list);
            var pattern = Pattern.compile("ORD-\\d{6,12}-\\d{2,6}");
            String id = list.getOutput().stream().filter(TextBlock.class::isInstance)
                    .map(b -> ((TextBlock) b).getText()).flatMap(body -> pattern.matcher(body).results())
                    .findFirst().orElseThrow().group();
            var intent = Map.of("domain", "ORDER", "action", "DETAIL", "relation", "NEW",
                    "evidence", List.of("C1"), "binding", "E1", "exclude", List.of());
            var agent = properties.getAgent();
            var run = new RouteRun(1, "查订单 " + id, null, null, false, agent, catalog, () -> assertNotNull(ctx.getUserId()));
            var denied = new RouteRun(2, "不要查订单 " + id, null, null, false, agent, catalog,
                    () -> assertNotNull(ctx.getUserId()));
            // 默认策略只给有依据的订单开放详情，停派时只允许对话控制。
            var visible = tools.visible(kit.getToolSchemas(), false, run);
            assertEquals(1, visible.stream().filter(t -> ((Map<?, ?>) t.getParameters()
                .get("properties")).containsKey("orderId")).count());
            assertEquals(1, tools.visible(kit.getToolSchemas(), true, run).size());
            assertEquals(visible.stream().map(s -> s.getName()).toList(),
                    tools.visible(kit.getToolSchemas(), false, denied).stream().map(s -> s.getName()).toList());
            for (var schema : visible) {
                var props = (Map<?, ?>) schema.getParameters().get("properties");
                assertTrue(props.containsKey("_intent"));
                assertFalse(props.containsKey("traceId"));
                assertFalse(props.containsKey("callerToken"));
            }
            String name = visible.stream().filter(s -> tools.permissions("ORDER").containsKey(s.getName()))
                    .findFirst().orElseThrow().getName();
            var call = new ToolUseBlock("r1", name, Map.of("orderId", id, "_intent", intent));
            // 同一编号是否被排除只看主 Agent 的声明，授权边界拒绝自相矛盾的提案。
            var excluded = new java.util.HashMap<String, Object>(intent);
            excluded.put("exclude", List.of("ORDER"));
            var conflict = new ToolUseBlock("x", name, Map.of("orderId", id, "_intent", excluded));
            assertThrows(RouteDecision.RejectedException.class, () -> denied.approve(List.of(conflict), tools));
            assertThrows(RouteDecision.RejectedException.class, () -> denied.branch("x", "ORDER"));
            var clean = run.approve(List.of(call), tools).getFirst();
            assertEquals(1, clean.getInput().size());
            assertFalse(clean.getContent().contains("_intent"));
            var branch = run.openBranch(clean.getId(), "ORDER", clean.getName(), tools, () -> assertNotNull(ctx.getUserId()));
            var param = approvedParam(run, branch, ctx, clean);
            String remoteName = param.getToolUseBlock().getName();
            assertFalse(((Map<?, ?>) kit.getTool(remoteName).getParameters().get("properties")).containsKey("_intent"));
            assertThrows(RouteDecision.RejectedException.class, () -> branch.beforeRemote(remoteName,
                    ToolCallParam.builder(param).input(Map.of("orderId", "A100")).build()));
            var result = kit.getTool(remoteName).callAsync(param).block();
            assertNotNull(result);
            assertNotEquals(ToolResultState.ERROR, result.getState());
            assertTrue(result.getOutput().stream()
                    .anyMatch(b -> b instanceof TextBlock text && text.getText().contains(id)));
            assertThrows(RouteDecision.RejectedException.class, () -> branch.beforeRemote(remoteName, param));
        }
    }

    /** AT-MA-01/04：用真实发现的契约校验同域并行、越权、超限和整批拒绝。 */
    @Test
    void approvedTasksHaveSeparateDomainScopes() {
        var properties = DomainTestConfig.load();
        var catalog = new DomainCatalog(properties);
        var client = new AiCsProperties.Mcp.Client();
        client.setId(catalog.require("ORDER").client());
        client.setBaseUrl(System.getenv("AICS_MCP_BASE_URL"));
        client.setCallerSecret(System.getenv("AICS_MCP_CALLER_SECRET"));
        assertNotNull(client.getCallerSecret());
        assertTrue(client.getBaseUrl().startsWith("http://127.0.0.1:"));
        properties.getMcp().setClients(List.of(client));
        try (var registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            var registrar = new McpToolRegistrar(registry);
            var tools = registrar.routeTools(catalog, false);
            var kit = new Toolkit();
            registrar.registerAll(kit);
            var agent = properties.getAgent();
            var run = new RouteRun(1, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertFalse(kit.getToolNames().isEmpty()));
            String name = tools.visible(kit.getToolSchemas(), false, run).stream()
                    .filter(s -> tools.permissions("ORDER").containsKey(s.getName())).findFirst().orElseThrow().getName();
            var first = detail(name, "first", "A100", "E1");
            var second = detail(name, "second", "C846", "E2");
            assertEquals(2, run.approve(List.of(first, second), tools).size());
            assertEquals(1, run.branch("first", "ORDER"));
            assertEquals(2, run.branch("second", "ORDER"));
            // 两项均直调由主 Agent 汇总，只有包含真实委派的混合批次才标编排。
            assertEquals("main", run.routedAgent());
            var mixed = new RouteRun(6, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            var delegate = new ToolUseBlock("delegate", catalog.require("ORDER").delegate(),
                    Map.of("target", "C846", "task", "查询当前状态", "_intent", second.getInput().get("_intent")));
            assertEquals(2, mixed.approve(List.of(first, delegate), tools).size());
            assertEquals("orchestrator", mixed.routedAgent());
            assertThrows(RouteDecision.RejectedException.class, () -> run.branch("first", "TICKET"));
            assertThrows(RouteDecision.RejectedException.class, () -> run.approve(List.of(first), tools));

            // AT-HYBRID-02：同一对象换入口或改任务描述也不能重复读。
            var duplicate = new RouteRun(7, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            assertThrows(RouteDecision.RejectedException.class, () -> duplicate.approve(List.of(delegate, second), tools));
            assertThrows(RouteDecision.RejectedException.class, () -> duplicate.branch("delegate", "ORDER"));
            assertThrows(RouteDecision.RejectedException.class, () -> mixed.openBranch("first", "ORDER",
                    delegate.getName(), tools, () -> fail("不应进入委派")));
            var scope = mixed.openBranch("delegate", "ORDER", delegate.getName(), tools, () -> assertTrue(mixed.finalPass()));
            assertThrows(RouteDecision.RejectedException.class, scope::finish);
            var view = scope.prepare(new io.agentscope.core.middleware.ReasoningInput(List.of(), kit.getToolSchemas(), null));
            assertEquals(1, view.tools().size());
            assertEquals(name, view.tools().getFirst().getName());
            assertThrows(RouteDecision.RejectedException.class, () -> scope.approve(
                    new ToolUseBlock("swap", name, Map.of("orderId", "A100"))));
            assertThrows(RouteDecision.RejectedException.class, () -> scope.approve(
                    new ToolUseBlock("other", tools.permissions("TICKET").keySet().iterator().next(),
                            Map.of("ticketNo", "C846"))));
            assertThrows(RouteDecision.RejectedException.class, () -> scope.approve(
                    new ToolUseBlock("identity", name, Map.of("orderId", "C846", "callerToken", "invalid"))));
            var cap = new RouteRun(8, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            agent.getRouting().setMaxDelegations(0);
            assertThrows(RouteDecision.RejectedException.class, () -> cap.approve(List.of(first, delegate), tools));
            assertThrows(RouteDecision.RejectedException.class, () -> cap.branch("first", "ORDER"));
            agent.getRouting().setMaxDelegations(3);
            var rejected = new RouteRun(2, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            var invalid = detail(name, "second", "C846", "E1");
            assertThrows(RouteDecision.RejectedException.class, () -> rejected.approve(List.of(first, invalid), tools));
            assertThrows(RouteDecision.RejectedException.class, () -> rejected.branch("first", "ORDER"));
            assertEquals("main", rejected.routedAgent());
            // 同一批别的分支声明了排除时，第一项也不得先发。
            var conflict = new RouteRun(4, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            var correction = Map.of("domain", "ORDER", "action", "DETAIL", "relation", "CORRECT",
                    "evidence", List.of("C1"), "binding", "E2", "exclude", List.of("E1"));
            var replacement = new ToolUseBlock("replacement", name, Map.of("orderId", "C846", "_intent", correction));
            assertThrows(RouteDecision.RejectedException.class, () -> conflict.approve(List.of(first, replacement), tools));
            assertThrows(RouteDecision.RejectedException.class, () -> conflict.branch("first", "ORDER"));
            // 知识动作没有成功回执，不能冒充业务详情失败并要求用户提供编号。
            var consult = new RouteRun(5, "退货政策", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            var explain = Map.of("domain", "GENERAL", "action", "EXPLAIN", "relation", "NEW",
                    "evidence", List.of("C1"), "binding", "", "exclude", List.of());
            var query = new ToolUseBlock("policy", RouteTools.KNOWLEDGE,
                    Map.of("query", "退货政策", "_intent", explain));
            consult.approve(List.of(query), registrar.routeTools(catalog, true));
            assertEquals("暂时无法核实相关政策或流程，请稍后再试。", consult.answer(""));
            assertNull(consult.snapshot("", 1L));
            agent.getRouting().setMaxSubtasks(1);
            var limited = new RouteRun(3, "查 A100 和 C846", null, null, false, agent, catalog,
                    () -> assertNotNull(tools.domain(name)));
            assertThrows(RouteDecision.RejectedException.class, () -> limited.approve(List.of(first, second), tools));
            assertThrows(RouteDecision.RejectedException.class, () -> limited.branch("first", "ORDER"));
        }
    }

    /** AT-CAT-01/03：真实双端点中同名工具按新领域来源分派，回执字段不符必须拒绝。 */
    @Test
    void configuredThirdDomainChecksRealSourceAndReceipt() {
        var properties = DomainTestConfig.load("domain-delivery.yml");
        for (var client : properties.getMcp().getClients()) {
            assertTrue(client.getBaseUrl().startsWith("http://127.0.0.1:"));
            assertFalse(client.getCallerSecret().isBlank());
        }
        try (var registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            var registrar = new McpToolRegistrar(registry);
            var kit = new Toolkit();
            registrar.registerAll(kit);
            kit.registerAgentTool(new RouteTools.Control());
            var ctx = RuntimeContext.builder().userId("1:6").sessionId("domain-it").build();
            ctx.put("turnId", "domain-it");
            var list = kit.getTool("shipments__list_orders").callAsync(ToolCallParam.builder()
                    .runtimeContext(ctx).input(Map.of()).build()).block();
            assertNotNull(list);
            var pattern = Pattern.compile("ORD-\\d{6,12}-\\d{2,6}");
            String id = list.getOutput().stream().filter(TextBlock.class::isInstance)
                    .map(b -> ((TextBlock) b).getText()).flatMap(body -> pattern.matcher(body).results())
                    .findFirst().orElseThrow().group();
            verifyDelivery(properties, registrar, kit, id, true);
            // 只改变校验策略，执行同一真实工具，不改写工具结果。
            var delivery = properties.getAgent().getDomains().get("delivery");
            delivery.setReceiptStatus("ticketNo");
            verifyDelivery(properties, registrar, kit, id, false);
            delivery.setField("unknownField");
            assertThrows(IllegalStateException.class, () -> registrar.routeTools(new DomainCatalog(properties), false));
        }
    }

    /** AT-DELEGATE-02/03：验证真实双端点的工具视图、逐步回执、禁止重放和最后一轮预算。 */
    @Test
    void twoSourcesRequireSeparateVerifiedObservations() {
        var properties = DomainTestConfig.load("domain-multiple-reads.yml");
        var catalog = new DomainCatalog(properties);
        for (var client : properties.getMcp().getClients()) {
            assertTrue(client.getBaseUrl().startsWith("http://127.0.0.1:"));
            assertFalse(client.getCallerSecret().isBlank());
        }
        try (var registry = new McpToolkitConfig().mcpClientRegistry(properties)) {
            var registrar = new McpToolRegistrar(registry);
            var kit = new Toolkit();
            registrar.registerAll(kit);
            var tools = registrar.routeTools(catalog, false);
            var ctx = RuntimeContext.builder().userId("1:6").sessionId("two-reads").build();
            ctx.put("turnId", "two-reads");
            var list = kit.getTool("shipments__list_orders").callAsync(ToolCallParam.builder()
                    .runtimeContext(ctx).input(Map.of()).build()).block();
            assertNotNull(list);
            String target = list.getOutput().stream().filter(TextBlock.class::isInstance)
                    .map(b -> ((TextBlock) b).getText())
                    .flatMap(body -> Pattern.compile("ORD-\\d{6,12}-\\d{2,6}").matcher(body).results())
                    .findFirst().orElseThrow().group();
            var input = new io.agentscope.core.middleware.ReasoningInput(List.of(), kit.getToolSchemas(), null);
            for (int limit : List.of(2, 3)) {
                properties.getAgent().getRouting().setBranchMaxIters(limit);
                var run = new RouteRun(limit, "核验订单 " + target, null, null, false, properties.getAgent(),
                        catalog, () -> assertNotNull(ctx.getUserId()));
                String name = catalog.require("ORDER").delegate();
                var intent = detail(name, "request", target, "E1").getInput().get("_intent");
                var call = new ToolUseBlock("delegate", name, Map.of("target", target,
                        "task", "比较两个来源", "_intent", intent));
                run.approve(List.of(call), tools);
                var scope = run.openBranch("delegate", "ORDER", name, tools, () -> assertTrue(run.finalPass()));
                var view = scope.prepare(input);
                assertEquals(2, view.tools().size());
                for (int i = 1; i < limit; i++) {
                    var tool = view.tools().getFirst();
                    var choice = new ToolUseBlock("read-" + i, tool.getName(), Map.of("orderId", target));
                    scope.approve(choice);
                    var result = kit.getTool(tool.getName()).callAsync(approvedParam(run, scope, ctx, choice)).block();
                    assertNotNull(result);
                    assertNotEquals(ToolResultState.ERROR, result.getState());
                    assertThrows(RouteDecision.RejectedException.class, scope::finish);
                    view = scope.prepare(input);
                    assertTrue(view.tools().stream().noneMatch(t -> t.getName().equals(tool.getName())));
                    assertThrows(RouteDecision.RejectedException.class, () -> scope.approve(choice));
                }
                assertTrue(view.tools().isEmpty());
                scope.finish();
                assertThrows(RouteDecision.RejectedException.class, () -> scope.prepare(input));
            }
        }
    }

    /** 验证动态协议、单次授权、真实签名及成功或拒绝语义。 */
    private void verifyDelivery(AiCsProperties properties, McpToolRegistrar registrar, Toolkit kit,
                                String id, boolean valid) {
        var catalog = new DomainCatalog(properties);
        var tools = registrar.routeTools(catalog, false);
        var run = new RouteRun(1, "查配送单 " + id, null, null, false, properties.getAgent(), catalog,
                () -> assertTrue(catalog.choices().contains("DELIVERY")));
        var visible = tools.visible(kit.getToolSchemas(), false, run);
        assertEquals(1, visible.stream().filter(t -> ((Map<?, ?>) t.getParameters()
                .get("properties")).containsKey("orderId")).count());
        assertTrue(tools.instructions().contains(catalog.require("DELIVERY").description()));
        String name = visible.stream().filter(s -> tools.permissions("DELIVERY").containsKey(s.getName()))
                .findFirst().orElseThrow().getName();
        assertTrue(name.startsWith("shipments__"));
        var decision = Map.of("domain", "DELIVERY", "action", "DETAIL", "relation", "NEW",
                "evidence", List.of("C1"), "binding", "E1", "exclude", List.of());
        var call = new ToolUseBlock("delivery", name, Map.of("orderId", id, "_intent", decision));
        var clean = run.approve(List.of(call), tools).getFirst();
        assertEquals("main", run.routedAgent());
        var ctx = RuntimeContext.builder().userId("1:6").sessionId("domain-it").build();
        ctx.put("turnId", "domain-it");
        var branch = run.openBranch(clean.getId(), "DELIVERY", clean.getName(), tools, () -> assertNotNull(ctx.getUserId()));
        var param = approvedParam(run, branch, ctx, clean);
        String remoteName = param.getToolUseBlock().getName();
        assertTrue(remoteName.startsWith("shipments__"));
        var result = kit.getTool(remoteName).callAsync(param).block();
        assertNotNull(result);
        assertEquals(valid, result.getState() != ToolResultState.ERROR);
    }

    /** 直调用主链已批准的原始动作。签名前仍由独立作用域校验对象、单次授权和回执。 */
    private ToolCallParam approvedParam(RouteRun run, DomainScope scope, RuntimeContext ctx, ToolUseBlock clean) {
        ctx.put(RouteRun.KEY, run);
        scope.attach(ctx);
        return ToolCallParam.builder().runtimeContext(ctx).toolUseBlock(clean).input(clean.getInput()).build();
    }

    /** 构造协议校验输入，客户端名称取自实际工具发现，不提供任何工具结果。 */
    private ToolUseBlock detail(String name, String call, String target, String ref) {
        var decision = Map.of("domain", "ORDER", "action", "DETAIL", "relation", "NEW",
                "evidence", List.of("C1"), "binding", ref, "exclude", List.of());
        return new ToolUseBlock(call, name, Map.of("orderId", target, "_intent", decision));
    }
}
