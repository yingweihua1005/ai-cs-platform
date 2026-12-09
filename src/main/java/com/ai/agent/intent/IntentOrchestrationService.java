package com.ai.agent.intent;

import com.ai.agent.DomainAgentRegistry;
import com.ai.config.AiCsProperties;
import com.ai.dto.ModelMessage;
import com.ai.service.DiagnosticRecorder;
import com.ai.service.ModelGateway;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 意图编排服务（R3 intent-routing 收口，design §4 全部 6 项机制的执行入口）。
 *
 * <p>三条轮次链路（TurnService / TurnStreamService / TurnChatService）在守卫之后、
 * Runtime 之前调用 {@link #resolve}；返回值 {@link Outcome} 承载意图结果、寒暄短路
 * 判定与诊断回写动作，调用方据此决定「短路收口」还是「路由执行」。
 *
 * <p><b>执行顺序（design §4.2 解析链）</b>：
 * <ol>
 *   <li>规则多标签分类（{@link IntentRouter}）——当前句正则提取订单号（权威路径）；</li>
 *   <li>会话上下文订单号兜底（{@link SlotResolver}）——当前句无号时回查 turn 表；</li>
 *   <li>寒暄短路安全线判定（四条件合成 + {@link ChitchatShortcutter} 白名单）；</li>
 *   <li>小模型上下文补判（{@link ContextIntentResolver}）——仅规则零命中且依赖上文时；</li>
 *   <li>城市弱格式槽位抽取（{@link SlotExtractor}）——仅 GEO/WEATHER 轮且开关开启时；</li>
 *   <li>诊断树 INTENT / INTENT_CTX 节点落库（观测数据，失败不阻断）。</li>
 * </ol>
 *
 * <p><b>降级矩阵（design §8）</b>：规则异常→GENERAL 继续轮次；补判超时/失败→退让规则
 * 结果；上下文号读取失败→视为无号走澄清。意图是增强不是门禁，任何旁路失败不阻断主链路。
 *
 * <p><b>多实例</b>：无状态——上下文从 turn 表读、补判是无状态单轮小模型调用，
 * 不维护任何进程内会话状态（design §5「意图层上下文 vs 主模型会话状态」）。
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IntentOrchestrationService {

    /** 规则层分类器（含当前句订单号正则提取）。 */
    private final IntentRouter intentRouter;

    /** 会话上下文订单号兜底。 */
    private final SlotResolver slotResolver;

    /** 弱格式槽位 LLM 抽取（城市；订单号强格式在规则层正则提取）。 */
    private final SlotExtractor slotExtractor;

    /** 小模型补判（提示词与解析）。 */
    private final ContextIntentResolver contextResolver;

    /** 小模型网关（补判执行）。 */
    private final ModelGateway modelGateway;

    /** 诊断树记录器（INTENT / INTENT_CTX / ROUTE / 槽位门节点）。 */
    private final DiagnosticRecorder diagnosticRecorder;

    /** 平台配置。 */
    private final AiCsProperties properties;

    /** 领域 Agent 注册表（路由决策消费：tag → 领域 Agent）。 */
    private final DomainAgentRegistry domainAgentRegistry;

    /**
     * 意图解析结果：路由层消费的唯一对象（不存在「意图层一份、执行层一份」的双真相源）。
     *
     * @param intent        意图结果（标签 + 槽位 + 来源；永远非空）
     * @param chitchatShort 是否命中寒暄短路（安全线四条件 + 白名单全满足）
     * @param chitchatKind  寒暄类别（greeting/thanks/farewell；短路时非空）
     * @param chitchatReply 短路模板话术（短路时非空）
     */
    public record Outcome(IntentResult intent, boolean chitchatShort,
                         String chitchatKind, String chitchatReply) {

        /**
         * 非短路结果的便捷构造。
         *
         * @param intent 意图结果
         * @return 非短路 Outcome
         */
        static Outcome normal(IntentResult intent) {
            return new Outcome(intent, false, null, null);
        }
    }

    /**
     * 单标签路由决策（R3 tasks 4.2/4.3/4.4，design §3「ROUTE：单标签直达」）。
     *
     * <p>两条轮次链路（TurnService / TurnChatService）在意图解析后调用
     * {@link #decideRoute} 获得本对象，按 {@code gateBlocked} 分流：
     * <ul>
     *   <li>{@code gateBlocked=true}：槽位门拦截（缺订单号前置澄清）——不启动 Agent、
     *       不调 MCP、无模型调用，直接以 {@code gateReply} 澄清话术收口（SUCCEEDED）；</li>
     *   <li>{@code gateBlocked=false}：正常路由执行——{@code domainAgent != null} 表示
     *       直达领域 Agent（streamDomain），null 表示走主 Agent（streamPrimary）。</li>
     * </ul>
     *
     * @param intent      意图结果（决策输入，回传给调用方落库用）
     * @param domainAgent 领域 Agent；null 表示路由到主 Agent（GENERAL 或无映射标签）
     * @param routedAgent 路由目标标识（turn.routed_agent 落库值：领域 id / "main"）
     * @param gateBlocked 槽位门是否拦截本轮（true = 前置澄清收口）
     * @param gateReply   槽位门拦截时的澄清话术（gateBlocked=true 时非空）
     */
    public record RoutingDecision(IntentResult intent, io.agentscope.harness.agent.HarnessAgent domainAgent,
                                  String routedAgent, boolean gateBlocked, String gateReply) {
    }

    /**
     * 执行意图解析全链（规则 → 上下文兜底 → 寒暄安全线 → 补判 → 诊断落库）。
     *
     * <p>本方法不抛异常：意图层任何失败都降级为 GENERAL 继续（design §8「意图是增强
     * 不是门禁」）；调用方拿到 Outcome 后自行决定短路收口或路由执行。
     *
     * @param tenantId     租户 ID（诊断落库）
     * @param sessionId    会话 ID（上下文兜底查询窗口）
     * @param turnId       当前轮次 ID（上下文查询排除自身；诊断落库）
     * @param userId       用户 ID（诊断落库）
     * @param message      守卫后的用户消息（匹配只读不改写）
     * @return 解析结果（永远非 null；intent.tags 永远非空）
     */
    public Outcome resolve(Long tenantId, long sessionId, long turnId,
                           String userId, String message) {
        // ── 1) 规则层：多标签分类 + 当前句订单号（权威路径）──
        IntentResult result;
        try {
            result = intentRouter.classify(message);
        } catch (Exception e) {
            // 降级（design §8）：规则异常归 GENERAL + 告警，轮次继续
            log.error("意图规则分类异常，降级 GENERAL：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            result = new IntentResult(List.of(), null,
                    IntentResult.OrderNoSource.NONE, null, false);
        }

        // ── 2) 会话上下文订单号兜底：当前句无号时回查 turn 表最近 N 轮 ──
        boolean orderNoFromCtx = false;
        if (!result.hasOrderNo()) {
            String ctxOrderNo = slotResolver.resolveContextOrderNo(sessionId, turnId);
            if (ctxOrderNo != null) {
                // 回写进同一结果对象（design §4.2：不存在双真相源）
                result = new IntentResult(result.tags(), ctxOrderNo,
                        IntentResult.OrderNoSource.CONTEXT, result.city(), result.ctxResolved());
                orderNoFromCtx = true;
            }
        }

        // ── 3) 寒暄短路安全线（spec 四条件全满足才允许）──
        // 条件 1：规则标签为且仅为 GENERAL（CHITCHAT 标签命中说明句中有寒暄关键词——
        //         规则表配置了 CHITCHAT 标签时由 classify 命中，归 GENERAL 的验证见下）
        // 条件 2/3：无当前句订单号、无上下文订单号（orderNoFromCtx 已含）
        // 条件 4：白名单匹配（归一化后完全由寒暄 token 组成）
        if (result.isOnly(IntentCategory.GENERAL.name()) && !result.hasOrderNo()) {
            if (ChitchatShortcutter.matches(message)) {
                String kind = ChitchatShortcutter.kindOf(message);
                String reply = ChitchatShortcutter.replyFor(message);
                recordIntentNode(tenantId, sessionId, turnId, userId,
                        result, "CHITCHAT_SHORT", kind);
                log.info("寒暄短路：turnId={} kind={}", turnId, kind);
                return new Outcome(result, true, kind, reply);
            }
        }

        // ── 4) 小模型上下文补判：仅规则零命中且句子依赖上文 ──
        boolean ruleZeroHit = result.isOnly(IntentCategory.GENERAL.name());
        if (ruleZeroHit) {
            int maxShortChars = properties.getAgent().getIntent().getChitchatMaxChars() == null
                    ? 10 : properties.getAgent().getIntent().getChitchatMaxChars();
            ContextIntentResolver.Trigger trigger = contextResolver.shouldResolve(
                    message, orderNoFromCtx, maxShortChars);
            if (trigger != ContextIntentResolver.Trigger.NOT_NEEDED) {
                result = resolveWithContext(tenantId, sessionId, turnId, userId,
                        result, trigger, message);
            }
        }

        // ── 4.5) 城市弱格式槽位抽取：仅 GEO/WEATHER 轮触发 LLM（寒暄/订单轮不白烧调用）──
        // 放在补判之后：指代句「上海那边天气怎么样」含关键词会直接命中 WEATHER；
        // 零命中短句经补判补出 GEO/WEATHER 后同样应抽城市——两路汇合到同一触发判据
        if (result.hasCitySignal() && result.city() == null) {
            String city = slotExtractor.extractCity(message, true,
                    msgs -> {
                        try {
                            return modelGateway.callSmall(msgs).getText();
                        } catch (Exception e) {
                            // LLM 失败回退 null 由 SlotExtractor 内部处理（此处抛出会让
                            // Function.apply 包装检查异常，统一转 null 交由回退逻辑）
                            return null;
                        }
                    });
            if (city != null) {
                result = new IntentResult(result.tags(), result.orderNo(),
                        result.orderNoSrc(), city, result.ctxResolved());
            }
        }

        // ── 5) 诊断树 INTENT 节点落库（观测数据，失败不阻断）──
        recordIntentNode(tenantId, sessionId, turnId, userId,
                result, result.ctxResolved() ? "CTX_RESOLVED" : "RULE", null);
        return Outcome.normal(result);
    }

    /**
     * 单标签路由决策（R3 tasks 4.2/4.3，design §3）：意图结果 → 领域 Agent 直达或主 Agent。
     *
     * <p>调用时机：{@link #resolve} 返回非寒暄短路的 Outcome 之后、Agent 执行之前；
     * 本方法只做决策不执行（执行在链路层，保持「决策与执行分离」——决策可单测、执行可流式）。
     *
     * <p><b>路由语义（spec「领域 Agent 注册与 MCP server 绑定」）</b>：
     * <ul>
     *   <li>单标签：第一个标签查 DomainAgentRegistry.byTag——ORDER→order-agent、
     *       TICKET→ticket-agent、GEO/WEATHER→geo-agent；无映射（含 GENERAL）走主 Agent；</li>
     *   <li>多标签（混合轮）：本阶段路由决策退化为「mixed」占位（不直达任何领域 Agent），
     *       执行走主 Agent 串行——5.x 混合并行编排接入后由 MixedIntentOrchestrator 接管，
     *       本方法对混合轮不做槽位门判定（门按分支拦是编排器职责，design §4.6）。</li>
     * </ul>
     *
     * <p><b>槽位门（tasks 4.4，design §4.6 单标签整轮拦截）</b>：单标签且标签需要订单号
     * （ORDER/LOGISTICS）且本轮与会话上文均无订单号且非列表意图时，返回拦截决策——
     * 调用方不启动 Agent、不调 MCP、无模型调用，直接以澄清话术收口。
     * fail-open 分层对齐旧平台（AgentTurnRunner:563-580）：句中有疑似 ID token 时放行，
     * 误放行最坏是一次「查无此号」，硬拦最坏是把给了号的用户挡在门外。
     *
     * @param tenantId  租户 ID（诊断落库）
     * @param sessionId 会话 ID（诊断落库）
     * @param turnId    轮次 ID（诊断落库）
     * @param userId    用户 ID（诊断落库）
     * @param intent    意图结果（resolve 的产物）
     * @param message   守卫后的用户消息（列表意图与疑似 ID token 判定）
     * @return 路由决策（永远非 null；gateBlocked=true 时 domainAgent 恒 null）
     */
    public RoutingDecision decideRoute(Long tenantId, long sessionId, long turnId,
                                       String userId, IntentResult intent, String message) {
        // 混合轮：决策占位（执行走主 Agent 串行，5.x 由编排器接管）
        if (intent.isMixed()) {
            recordRouteNode(tenantId, sessionId, turnId, userId,
                    intent, "mixed", "multi-tag", null);
            return new RoutingDecision(intent, null, "mixed", false, null);
        }

        String tag = intent.tags().get(0);
        // 单标签路由：查领域映射（GENERAL 与未配置映射的标签返回 null → 主 Agent）。
        // routed_agent 落领域 id 而非标签小写：一个领域可承接多标签（GEO/WEATHER→geo），
        // 落库值与 domains[].id 一致才能与领域配置对账。
        io.agentscope.harness.agent.HarnessAgent domain = domainAgentRegistry.byTag(tag);
        String domainId = domainAgentRegistry.domainIdForTag(tag);
        String routedAgent = domain != null ? domainId : "main";

        // 槽位门（tasks 4.4）：需要订单号的域 + 缺号 + 非列表意图 → 拦截或 fail-open。
        // 门判据只看标签不看领域映射是否存在——主 Agent 路径同样会拿空号调工具
        // （旧平台实测：物流专员遵守了约束、订单专员仍拿空 orderId 调了 get_order），
        // 所以 ORDER 标签未配置领域映射时门同样生效。
        String gateReply = null;
        if (requiresOrderNo(tag) && !intent.hasOrderNo()
                && !slotExtractor.isListIntent(message)) {
            if (slotExtractor.hasPlausibleIdToken(message)) {
                // fail-open 放行：严格正则没认出但句中有「号一样的东西」——模型自己读号，
                // 库是权威裁决；拦截证据记录到 ROUTE 节点（gate=fail_open）
                recordRouteNode(tenantId, sessionId, turnId, userId,
                        intent, routedAgent, "fail_open", tag);
            } else {
                // 前置澄清：确定性话术不经过模型（措辞稳定、可回归），轮次不启动 Agent
                gateReply = clarifyTextFor(tag);
                recordRouteNode(tenantId, sessionId, turnId, userId,
                        intent, routedAgent, "gate_clarify", tag);
                return new RoutingDecision(intent, null, routedAgent, true, gateReply);
            }
        } else {
            recordRouteNode(tenantId, sessionId, turnId, userId,
                    intent, routedAgent, domain != null ? "domain_direct" : "main_fallback", tag);
        }
        return new RoutingDecision(intent, domain, routedAgent, false, null);
    }

    /**
     * 标签是否需要订单号槽位（对齐旧平台 requiresOrderNo：ORDER/LOGISTICS 域）。
     *
     * <p>工单/城市/通用域不做前置拦截——它们的工具入参不含订单号（ticket 按 userId 查、
     * weather 按 city 查）；订单与物流的工具（get_order/get_logistics）缺号无法执行。
     *
     * @param tag 意图标签
     * @return true 表示该标签的执行需要订单号
     */
    private boolean requiresOrderNo(String tag) {
        return "ORDER".equals(tag) || "LOGISTICS".equals(tag);
    }

    /**
     * 缺订单号的确定性澄清话术（不经过模型，对齐旧平台 clarificationFor 措辞口径）。
     *
     * @param tag 意图标签（LOGISTICS 用物流话术，其余订单话术）
     * @return 澄清话术
     */
    private String clarifyTextFor(String tag) {
        String template = properties.getAgent().getIntent().getOrderClarifyText();
        String domainLabel = "LOGISTICS".equals(tag) ? "物流进度" : "订单详情";
        return template.replace("{tag}", domainLabel);
    }

    /**
     * 诊断树 ROUTE 节点落库（tasks 4.2 判据：路由目标 + 槽位门动作可查）。
     *
     * @param tenantId  租户 ID
     * @param sessionId 会话 ID
     * @param turnId    轮次 ID
     * @param userId    用户 ID
     * @param intent    意图结果
     * @param routedAgent 路由目标（领域 id / main / mixed）
     * @param action    路由动作（domain_direct / main_fallback / multi-tag / gate_clarify / fail_open）
     * @param gateTag   槽位门相关标签（门触发时记录被拦的标签）
     */
    private void recordRouteNode(Long tenantId, long sessionId, long turnId, String userId,
                                 IntentResult intent, String routedAgent, String action, String gateTag) {
        try {
            diagnosticRecorder.recordNode(turnId, tenantId, sessionId, userId, root -> {
                ObjectNode route = root.putObject("route");
                route.put("routedAgent", routedAgent);
                route.put("action", action);
                ArrayNode tagArray = route.putArray("tags");
                for (String tag : intent.tags()) {
                    tagArray.add(tag);
                }
                if (gateTag != null) {
                    route.put("gateTag", gateTag);
                }
            });
        } catch (Exception e) {
            log.warn("ROUTE 诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
        }
    }

    /**
     * 执行小模型上下文补判并合并结果（只补不推翻；超时/失败退让规则结果）。
     *
     * <p>超时控制：补判调用包裹独立超时预算（intent.context-resolve-timeout-ms）。
     * 实现方式：虚拟线程上执行 + orTimeout——比给 HttpClient 改动态超时更直接，
     * 且对任何失败形态（网络挂起/慢响应）统一生效。
     *
     * @param tenantId 租户 ID
     * @param sessionId 会话 ID（近况摘要来源）
     * @param turnId   轮次 ID
     * @param userId   用户 ID
     * @param ruleResult 规则层结果（补判失败时的退让基准）
     * @param trigger  触发原因（诊断记录）
     * @param message  当前用户消息
     * @return 合并后的意图结果（补判失败时原样返回规则结果）
     */
    private IntentResult resolveWithContext(Long tenantId, long sessionId, long turnId,
                                            String userId, IntentResult ruleResult,
                                            ContextIntentResolver.Trigger trigger, String message) {
        long timeoutMs = properties.getAgent().getIntent().getContextResolveTimeoutMs() == null
                ? 2_500 : properties.getAgent().getIntent().getContextResolveTimeoutMs();
        try {
            // 近况摘要：最近几轮用户消息（复用 SlotResolver 同窗口口径，从 turn 表读事实）
            String recentSummary = slotResolver.recentUserMessagesSummary(sessionId, turnId);
            List<String> knownTags = knownTags();
            List<ModelMessage> prompt = contextResolver.buildPrompt(
                    recentSummary, message, knownTags);

            // 虚拟线程执行补判 + 独立超时（JDK21：一次性旁路任务的正确线程形态）
            String raw = java.util.concurrent.CompletableFuture
                    .supplyAsync(() -> {
                        try {
                            return modelGateway.callSmall(prompt).getText();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .orTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .join();

            List<String> supplemented = contextResolver.parseTags(raw, knownTags);
            if (supplemented.isEmpty()) {
                // 模型判无补充 = 保持规则结果（这是合法结果，不是失败）
                recordCtxNode(tenantId, sessionId, turnId, userId,
                        trigger.name(), "NO_SUPPLEMENT", raw);
                return ruleResult;
            }
            // 只补不推翻：补判标签与 GENERAL 并存（GENERAL 在前，补充标签在后——保序）
            recordCtxNode(tenantId, sessionId, turnId, userId,
                    trigger.name(), String.join(",", supplemented), raw);
            return new IntentResult(
                    java.util.stream.Stream.concat(
                            ruleResult.tags().stream(), supplemented.stream()).toList(),
                    ruleResult.orderNo(), ruleResult.orderNoSrc(),
                    ruleResult.city(), true);
        } catch (Exception e) {
            // 降级（design §8）：补判超时/失败退让规则结果，不阻断主链路
            log.warn("上下文补判退让（超时或失败）：turnId={} trigger={} err={}",
                    turnId, trigger, e.getClass().getSimpleName());
            recordCtxNode(tenantId, sessionId, turnId, userId,
                    trigger.name(), "DEGRADED", null);
            return ruleResult;
        }
    }

    /**
     * 收集配置定义的全部合法标签（规则表标签 + 保留标签），供补判选择题式输出约束。
     *
     * @return 标签全集（有序去重）
     */
    private List<String> knownTags() {
        java.util.List<String> tags = new java.util.ArrayList<>();
        for (AiCsProperties.Agent.KeywordRule rule : properties.getAgent().getIntent().getRules()) {
            if (rule.getTag() != null && !rule.getTag().isBlank() && !tags.contains(rule.getTag())) {
                tags.add(rule.getTag());
            }
        }
        if (!tags.contains(IntentCategory.GENERAL.name())) {
            tags.add(IntentCategory.GENERAL.name());
        }
        return tags;
    }

    /**
     * 诊断树 INTENT 节点落库（读-合并-写，与 guard 节点同一棵 JSON 树）。
     *
     * <p>观测数据：失败只记日志，不阻断轮次。
     *
     * @param tenantId 租户 ID
     * @param sessionId 会话 ID
     * @param turnId 轮次 ID
     * @param userId 用户 ID
     * @param result 意图结果
     * @param source 来源标记（RULE / CTX_RESOLVED / CHITCHAT_SHORT）
     * @param chitchatKind 寒暄类别（短路时记录）
     */
    private void recordIntentNode(Long tenantId, long sessionId, long turnId, String userId,
                                  IntentResult result, String source, String chitchatKind) {
        try {
            diagnosticRecorder.recordNode(turnId, tenantId, sessionId, userId, root -> {
                ObjectNode intent = root.putObject("intent");
                ArrayNode tagArray = intent.putArray("tags");
                for (String tag : result.tags()) {
                    tagArray.add(tag);
                }
                intent.put("source", source);
                if (result.orderNo() != null) {
                    intent.put("orderNo", result.orderNo());
                    intent.put("orderNoSource", result.orderNoSrc().name());
                } else {
                    intent.putNull("orderNo");
                    intent.put("orderNoSource", "NONE");
                }
                // 城市槽位（弱格式 LLM 抽取）：有值才记，null 不占字段（诊断可读性）
                if (result.city() != null) {
                    intent.put("city", result.city());
                }
                if (chitchatKind != null) {
                    intent.put("chitchatKind", chitchatKind);
                }
            });
        } catch (Exception e) {
            log.warn("INTENT 诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
        }
    }

    /**
     * 诊断树 INTENT_CTX 补判节点落库。
     *
     * @param tenantId 租户 ID
     * @param sessionId 会话 ID
     * @param turnId 轮次 ID
     * @param userId 用户 ID
     * @param trigger 触发原因（ANAPHORA / CONTINUATION / SHORT_WITH_CONTEXT_SLOT）
     * @param outcome 补判结果（补充标签逗号分隔 / NO_SUPPLEMENT / DEGRADED）
     * @param raw 模型原始输出（截断记录，便于离线分析）
     */
    private void recordCtxNode(Long tenantId, long sessionId, long turnId, String userId,
                               String trigger, String outcome, String raw) {
        try {
            diagnosticRecorder.recordNode(turnId, tenantId, sessionId, userId, root -> {
                ObjectNode ctx = root.putObject("intent_ctx");
                ctx.put("trigger", trigger);
                ctx.put("outcome", outcome);
                // 原始输出截断 160 字符：诊断用摘要，不是全文重放
                ctx.put("raw", raw == null ? "" :
                        (raw.length() > 160 ? raw.substring(0, 160) + "…" : raw));
            });
        } catch (Exception e) {
            log.warn("INTENT_CTX 诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
        }
    }
}
