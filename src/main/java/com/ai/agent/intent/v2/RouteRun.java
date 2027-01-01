package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.event.ToolResultEndEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.stream.Collectors;
import static com.ai.agent.intent.v2.RouteDecision.RejectedException;

/**
 * 单轮决策上下文。SDK 复制 RuntimeContext 时仍共享本次调用的引用。
 * 仅在轮内保存批次、回执与已验证焦点，绝不把实例存入单例或会话记忆。
 * @author ai-cs-platform
 */
public final class RouteRun {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    /** 仅记录固定原因，避免在异常中携带内部调用参数。 */
    static final String PROTOCOL_ERROR = "模型正文包含 DSML 工具标记";
    /** 兼容全角或半角竖线及闭合标签，普通文本提及 DSML 不触发。 */
    private static final java.util.regex.Pattern TOOL_MARKUP = java.util.regex.Pattern.compile(
            "(?i)</?\\s*[｜|]++\\s*DSML\\s*[｜|]");
    static final String FOCUS = "F1";
    static final String PENDING = "P1";
    private static final int DELEGATION_FIELDS = 2;
    private static final int MAX_TASK_LENGTH = 512;
    private static final int MAX_QUESTION_LENGTH = 256;
    private static final String CONTROL_FIELD = "control";
    private static final String ASK = "ASK";
    private static final String QUESTION = "question";
    private static final Set<String> CONTROL_FIELDS = Set.of(CONTROL_FIELD, QUESTION);
    private static final String UNVERIFIED = "UNVERIFIED_RESULT";
    public static final String KEY = RouteRun.class.getName();
    public static final String CLARIFY = "请明确一下您现在想办理的事项和要查询的对象。";
    private static final String KNOWLEDGE_UNAVAILABLE = "暂时无法核实相关政策或流程，请稍后再试。";
    private final long turnId;
    private final RouteEvidence evidence;
    private final DomainCatalog catalog;
    private final RouteSnapshot previous;
    private final String focus;
    private final boolean replying;
    private final AiCsProperties.Agent.Routing config;
    private final Runnable ownerCheck;
    private final int limit;
    private final Map<String, Step> steps = new LinkedHashMap<>();
    private final Set<String> verified = new HashSet<>();
    private final Set<String> successful = new HashSet<>();
    private final Set<String> dispatched = new HashSet<>();
    private volatile String rejection;
    private volatile String rejectionReply = CLARIFY;
    private volatile boolean finalPass;
    /** 按工具调用 ID 保存本轮领域子 Agent 结论，隔离同域不同对象。 */
    private final Map<String, String> reports = new LinkedHashMap<>();
    private final Map<String, String> failures = new LinkedHashMap<>();
    private static final String PARTIAL = "PARTIAL_FAILURE";

    /** 轮内只保留决策、已验证参数和控制话术，绝不打印整个对象。 */
    private record Step(RouteDecision decision, ToolUseBlock call, String reply, boolean pending,
                        String target, boolean delegated) {
        /** 本地控制、知识和通用读取均不持有单对象权限。 */
        Step(RouteDecision decision, ToolUseBlock call, String reply, boolean pending) {
            this(decision, call, reply, pending, null, false);
        }
    }

    /** @param previous 可信紧邻快照 @param focus 受控解析的来源编号 @param ownerCheck 实际操作前的租约检查 */
    public RouteRun(long turnId, String input, RouteSnapshot previous, String focus, boolean replying,
                    AiCsProperties.Agent agent, DomainCatalog catalog, Runnable ownerCheck) {
        this.turnId = turnId;
        this.catalog = catalog;
        this.evidence = new RouteEvidence(input, catalog);
        this.previous = previous;
        this.focus = focus;
        this.replying = replying;
        this.config = agent.getRouting();
        this.ownerCheck = ownerCheck;
        this.limit = config.getMaxSubtasks();
    }

    /** @return 当前 SDK 作用域的对象，独立工具调用可能没有此属性。 */
    public static RouteRun current(RuntimeContext ctx) {
        return ctx == null ? null : (RouteRun) ctx.get(KEY);
    }

    /** @return 本轮可用的最小任务上下文，历史对话中的编号不构成可访问证据。 */
    public String context() {
        String history = "无可继承对象";
        if (previous != null) {
            history = previous.waitingFor() == null ? previous.domain() + " 焦点 F1=" + focus + "。若用户追问该对象当前情况，必须重新读取详情，严禁复述旧状态。若仅致谢、转述或告知则直接回答，不查询。"
                    : previous.domain() + " 待补 P1=" + previous.waitingFor() + " 可接裸号=" + replying;
        }
        String rule = "";
        if (evidence.bare()) {
            rule = replying && previous != null && previous.waitingFor() != null
                    ? "。当前为紧邻追问的回复，编号类型匹配时只使用 relation=SUPPLY，binding=P1，evidence=[\"C1\"]"
                    : "。当前裸号无可核验的待补，必须使用 CONFIRM_TARGET，禁止查询";
        }
        return "平台本轮证据：" + evidence.index() + "。上一轮：" + history + rule;
    }

    /** @return 只向模型暴露已经具备对象证据的详情能力，执行时还会逐字段复核。 */
    List<String> targets(String domain) {
        if (focus != null && previous != null && domain.equals(previous.domain()) && !evidence.hasEntities()) {
            return List.of(focus);
        }
        boolean pending = replying && previous != null && previous.waitingFor() != null
                && domain.equals(previous.domain());
        if (evidence.bare() && !pending) {
            return List.of();
        }
        return evidence.candidates(domain);
    }

    /** @return 只允许引用本轮对象或已经核实的上轮槽位，禁止使用任意文本作绑定。 */
    List<String> bindings(String domain) {
        if (focus != null && previous != null && domain.equals(previous.domain()) && !evidence.hasEntities()) {
            return List.of(FOCUS);
        }
        if (evidence.bare()) {
            // 裸号只有已确认的紧邻补槽这一条来源，不能同时向模型暴露等价的 E 引用。
            return targets(domain).isEmpty() ? List.of() : List.of(PENDING);
        }
        List<String> refs = new ArrayList<>(evidence.bindings(domain));
        if (replying && previous != null && previous.waitingFor() != null && domain.equals(previous.domain())) {
            refs.add(PENDING);
        }
        return refs;
    }

    /** @return 仅解释现有详情凭据，不增加可选的目标、分句或授权。 */
    String detailReferences(String domain) {
        var refs = bindings(domain);
        if (refs.equals(List.of(FOCUS)) || refs.equals(List.of(PENDING))) {
            return "本次接续引用 " + refs.getFirst() + "，evidence 取当前提问所在分句";
        }
        return evidence.references(domain);
    }

    /** @return 首次调用结束后只允许总结，不给模型第二次扩大范围的机会。 */
    boolean finalPass() {
        return finalPass;
    }

    /** @return 校验后的整批 SDK 调用，剥离所有 _intent，不允许半批执行。 */
    List<ToolUseBlock> approve(List<ToolUseBlock> calls, RouteTools tools) {
        ownerCheck.run();
        if (finalPass || calls.isEmpty() || calls.size() > limit) {
            throw new RejectedException("BATCH_LIMIT");
        }
        List<ToolUseBlock> clean = new ArrayList<>();
        Set<List<?>> objects = new HashSet<>();
        Set<String> exclusions = new HashSet<>();
        int delegations = 0;
        for (ToolUseBlock call : calls) {
            Map<String, Object> args = new LinkedHashMap<>(call.getInput());
            RouteDecision decision = RouteDecision.parse(args.remove(RouteTools.INTENT), catalog);
            exclusions.addAll(decision.exclude());
            boolean reusedId = call.getId() == null || call.getId().isBlank() || steps.containsKey(call.getId());
            if (reusedId || !evidence.validRefs(decision)) {
                throw new RejectedException("CONFLICT");
            }
            ToolUseBlock stripped = strip(call, args);
            Step step = validate(tools, stripped, decision);
            if (step.delegated() && ++delegations > config.getMaxDelegations()) {
                throw new RejectedException("DELEGATION_LIMIT");
            }
            // 同一对象即使换工具、换 task 或改为委派，也只允许一个执行入口。
            // 通用调用按结构比较实参，字段次序不应影响去重，文本拼接也可能产生歧义。
            List<?> key = isDetail(step) ? List.of(decision.domain(), step.target())
                    : List.of(decision.domain(), call.getName(), args);
            if (!objects.add(key)) {
                throw new RejectedException("DUPLICATE_ACTION");
            }
            steps.put(call.getId(), step);
            clean.add(stripped);
        }
        for (Step step : steps.values()) {
            RouteDecision d = step.decision();
            boolean read = isRemote(step) || step.pending();
            boolean denied = exclusions.contains(d.domain());
            if (isDetail(step)) {
                denied |= evidence.excluded(step.target(), exclusions);
            } else if (d.action() == RouteDecision.Action.LIST || d.action() == RouteDecision.Action.COUNT) {
                // 无筛选参数的集合无法排除特定记录，不能让整表读取越过本轮明确的对象排除。
                denied |= evidence.excludesObject(d.domain(), exclusions);
            }
            if (read && denied) {
                throw new RejectedException("NEGATION_CONFLICT");
            }
            if (steps.size() > 1 && step.reply() != null && !step.pending()) {
                throw new RejectedException("CONTROL_CONFLICT");
            }
        }
        finalPass = true;
        return clean;
    }

    /** 仅将已通过整批校验的单一动作投影为受控枚举，混合批次不把一个动作归给所有选择。 */
    void describeApproval(com.ai.diagnostic.TurnTrace.Span validation) {
        if (finalPass && steps.size() == 1) {
            var decision = steps.values().iterator().next().decision();
            validation.attr("domain", decision.domain()).attr("action", decision.action().name())
                    .attr("relation", decision.relation().name());
        }
    }

    /** SDK 同时消费结构化参数和原始文本。两者必须一致，移除决策字段后重建原始文本。 */
    private ToolUseBlock strip(ToolUseBlock call, Map<String, Object> args) {
        checkContent(call);
        try {
            return new ToolUseBlock(call.getId(), call.getName(), args, JSON.writeValueAsString(args),
                    call.getMetadata(), call.getState());
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new RejectedException("ARGUMENT_FORMAT");
        }
    }

    /** 主从调用均须检查 SDK 原文与结构化入参一致性。 */
    static void checkContent(ToolUseBlock call) {
        try {
            String raw = call.getContent();
            if (raw != null && !raw.isBlank() && !call.getInput().equals(JSON.readValue(raw, Map.class))) {
                throw new RejectedException("ARGUMENT_CONFLICT");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new RejectedException("ARGUMENT_FORMAT");
        }
    }

    /** @return 只有受信工具来源、声明动作和实际入参一致时才形成执行步骤。 */
    private Step validate(RouteTools tools, ToolUseBlock call, RouteDecision decision) {
        String domain = decision.domain();
        Map<String, Object> args = call.getInput();
        if (RouteTools.CONTROL.equals(call.getName())) {
            return controlStep(call, decision);
        }
        if (tools.knowledge(call.getName())) {
            if (decision.action() != RouteDecision.Action.EXPLAIN || !decision.binding().isEmpty()
                    || args.size() != 1 || !(args.get("query") instanceof String query)) {
                throw new RejectedException("INVALID_KNOWLEDGE_ACTION");
            }
            if (!evidence.supportsQuery(query)) {
                throw new RejectedException("UNBOUND_KNOWLEDGE");
            }
            return new Step(decision, call, null, false);
        }
        var read = tools.discovered().get(call.getName());
        if (read != null) {
            if (config.isSuspendReads() || evidence.bare()) {
                throw new RejectedException("READ_NOT_ALLOWED");
            }
            read.authorize(decision, args);
            return new Step(decision, call, null, false);
        }
        var direct = tools.permissions(domain).get(call.getName());
        String field = direct == null ? RouteTools.TARGET : direct.field();
        if (config.isSuspendReads() || !domain.equals(tools.domain(call.getName()))
                || decision.action() != RouteDecision.Action.DETAIL) {
            throw new RejectedException("CAPABILITY_MISMATCH");
        }
        if (!(args.get(field) instanceof String id) || id.isBlank()) {
            throw new RejectedException("INVALID_ARGUMENTS");
        }
        if (direct == null ? !validDelegation(args) : args.size() != 1) {
            throw new RejectedException("INVALID_ARGUMENTS");
        }
        checkObject(decision, domain, id);
        return new Step(decision, call, null, false, id, direct == null);
    }

    /** @return 委派预算为零时不显示委派入口，执行前仍校验整批数量。 */
    boolean delegationEnabled() {
        return config.getMaxDelegations() > 0;
    }

    /** @return 任务描述不承载其他对象，也不提供工具调用权限。 */
    private boolean validDelegation(Map<String, Object> args) {
        return args.size() == DELEGATION_FIELDS && args.get(RouteTools.TASK) instanceof String task
                && !task.isBlank() && task.length() <= MAX_TASK_LENGTH && !new RouteEvidence(task, catalog).hasEntities();
    }

    /** 当前句纠正优先，待补要求紧邻引用，历史仅可通过 F1 复用。 */
    private void checkObject(RouteDecision d, String domain, String id) {
        boolean sameDomain = previous != null && previous.domain().equals(domain)
                && previous.expiresAt() > System.currentTimeMillis();
        if (d.relation() == RouteDecision.Relation.FOLLOW_UP) {
            if (!sameDomain || !id.equals(focus) || !FOCUS.equals(d.binding()) || evidence.hasEntities()) {
                throw new RejectedException("INVALID_FOCUS");
            }
            return;
        }
        if (evidence.sourceRef(d, id) == null || d.relation() == RouteDecision.Relation.STOP) {
            throw new RejectedException("OBJECT_EVIDENCE");
        }
        boolean supply = d.relation() == RouteDecision.Relation.SUPPLY;
        if (supply != PENDING.equals(d.binding())) {
            throw new RejectedException("SLOT_REFERENCE");
        }
        boolean pending = sameDomain && previous.waitingFor() != null && replying;
        boolean needsSlot = evidence.bare() || supply;
        if (needsSlot && !pending) {
            throw new RejectedException("UNBOUND_SLOT");
        }
        if (evidence.bare() && !supply) {
            throw new RejectedException("SLOT_REFERENCE");
        }
    }

    /** 控制动作只核对结构化参数，追问文本通过原输出审核后才可建立补槽状态。 */
    private Step controlStep(ToolUseBlock call, RouteDecision d) {
        var args = call.getInput();
        if (!CONTROL_FIELDS.containsAll(args.keySet()) || !d.binding().isEmpty()
                || !(args.get(CONTROL_FIELD) instanceof String action)) {
            throw new RejectedException("INVALID_CONTROL");
        }
        if (!(args.getOrDefault(QUESTION, "") instanceof String question)) {
            throw new RejectedException("INVALID_CONTROL");
        }
        if (!ASK.equals(action) && !question.isEmpty()) {
            throw new RejectedException("INVALID_CONTROL");
        }
        boolean stop = "STOP".equals(action);
        if (stop != (d.action() == RouteDecision.Action.STOP) || stop != (d.relation() == RouteDecision.Relation.STOP)) {
            throw new RejectedException("INVALID_STOP");
        }
        switch (action) {
            case ASK:
                if (d.action() != RouteDecision.Action.DETAIL || DomainCatalog.GENERAL.equals(d.domain())
                        || question.isBlank() || question.length() > MAX_QUESTION_LENGTH
                        || TOOL_MARKUP.matcher(question).find()
                        || d.relation() == RouteDecision.Relation.SUPPLY
                        || d.relation() == RouteDecision.Relation.FOLLOW_UP) {
                    throw new RejectedException("ASK_ACTION");
                }
                return new Step(d, call, question.strip(), true);
            case "STOP":
                return new Step(d, call, "已停止本次查询，没有更改任何业务数据。", false);
            case "CONFIRM_TARGET":
                return new Step(d, call, CLARIFY, false);
            case "UNSUPPORTED":
                return new Step(d, call, "当前无法直接处理这项请求，请使用对应业务入口。", false);
            default:
                throw new RejectedException("INVALID_CONTROL");
        }
    }

    /** @return 由本轮批准步骤产生的控制答复，未授权调用不可读取其他任务。 */
    synchronized String control(String id) {
        ownerCheck.run();
        Step step = steps.get(id);
        if (!finalPass || rejected() || step == null || step.reply() == null || !dispatched.add(id)) {
            throw new RejectedException("CONTROL_NOT_APPROVED");
        }
        return step.reply();
    }

    /** 仅从已批准的委派读取目标和任务，每个分支只启动一次。 */
    synchronized DomainScope openBranch(String id, String domain, String name, RouteTools tools, Runnable checkCancellation) {
        branch(id, domain);
        var step = steps.get(id);
        if (!name.equals(step.call().getName()) || !dispatched.add(id)) {
            throw new RejectedException("DUPLICATE_BRANCH");
        }
        checkActive(id);
        var permitted = tools.permissions(domain);
        var discovered = tools.discovered().get(name);
        // 普通直调不获得同域详情权限。详情直调只取得当前工具，委派获得本域详情集合。
        Map<String, DomainCatalog.Read> reads = Map.of();
        if (step.delegated()) {
            reads = permitted;
        } else if (discovered == null) {
            reads = Map.of(name, permitted.get(name));
        }
        String task = step.delegated() ? (String) step.call().getInput().get(RouteTools.TASK) : null;
        return new DomainScope(step.target(), task,
                reads, discovered, config.getBranchMaxIters(), step.delegated() ? null : step.call(), () -> {
                    checkActive(id);
                    checkCancellation.run();
                });
    }

    /** 失租、停派或分支已失败时，禁止迟到结果产生新操作。 */
    private synchronized void checkActive(String id) {
        ownerCheck.run();
        if (config.isSuspendReads() || rejected() || failures.containsKey(id)) {
            throw new RejectedException("INACTIVE_BRANCH");
        }
    }

    /** @param event SDK 实际返回状态，错误或拒绝不能建立新焦点。 */
    public synchronized void result(ToolResultEndEvent event) {
        Step step = steps.get(event.getToolCallId());
        if (event.getState() != ToolResultState.SUCCESS || step == null || failures.containsKey(event.getToolCallId())
                || !step.call().getName().equals(event.getToolCallName())) {
            return;
        }
        boolean valid = step.reply() != null ? dispatched.contains(event.getToolCallId())
                : !isRemote(step) || verified.contains(event.getToolCallId());
        if (valid) {
            successful.add(event.getToolCallId());
        }
    }

    /** @param reason 内部固定码，拒绝后整个草案失效。 */
    public void reject(String reason) {
        rejection = reason;
    }

    /** 仅按整批已知工具的类型选择失败话术，不补写意图、不放行任何被拒绝的调用。 */
    void rejectBatch(String reason, boolean knowledgeOnly) {
        rejectionReply = knowledgeOnly ? KNOWLEDGE_UNAVAILABLE : CLARIFY;
        reject(reason);
    }

    /** @return 与 SDK 保存的本轮拒绝答复一致的用户提示。 */
    public String rejectionReply() {
        return rejectionReply;
    }

    /**
     * 在进入会话或交付用户前拒绝协议正文，不从中提取或执行任何参数。
     * @param text 已按顺序合并的模型文本或最终组装答复
     * @throws IllegalStateException 包含工具标记时由运行时按模型失败收口
     */
    static void checkAnswer(CharSequence text) {
        if (TOOL_MARKUP.matcher(text).find()) {
            throw new IllegalStateException(PROTOCOL_ERROR);
        }
    }

    /**
     * 复检最终答复，覆盖 SDK 终态校正和控制、部分失败等非增量文本来源。
     * @param candidate SDK 最终正文
     * @return 允许进入输出审核的文本
     * @throws IllegalStateException 组装结果包含 DSML 工具标记
     */
    public synchronized String answer(String candidate) {
        String result = assemble(candidate);
        checkAnswer(result);
        return result;
    }

    /**
     * 根据批次回执选择答复，纯控制只保留已批准的追问。
     * @param candidate SDK 最终正文
     * @return 尚需检查内部协议的组装结果
     */
    private String assemble(String candidate) {
        if (rejection != null) {
            return rejectionReply();
        }
        if (steps.size() != successful.size()) {
            if (!successful.isEmpty() && mixed()) {
                reject(PARTIAL);
                return partialAnswer(candidate);
            }
            reject(UNVERIFIED);
            if (steps.values().stream().allMatch(step -> RouteTools.KNOWLEDGE.equals(step.call().getName()))) {
                return KNOWLEDGE_UNAVAILABLE;
            }
            if (steps.values().stream().noneMatch(this::isDetail)) {
                return "本次查询未能完成，请稍后重试。";
            }
            return "本次请求未能完成，请确认相关编号和账号后重试。";
        }
        if (!steps.isEmpty() && steps.values().stream().allMatch(s -> s.reply() != null)) {
            return steps.values().stream().map(Step::reply).collect(Collectors.joining("\n"));
        }
        return includeQuestions(candidate);
    }

    /** 序号来自校验后的提交顺序，禁止模型指定子会话。 */
    synchronized int branch(String id, String domain) {
        Step step = steps.get(id);
        if (!finalPass || rejected() || step == null || !isRemote(step)
                || !domain.equals(step.decision().domain())) {
            throw new RejectedException("BRANCH_NOT_APPROVED");
        }
        return new ArrayList<>(steps.keySet()).indexOf(id) + 1;
    }

    /** @return 按动作数量区分，两个同域对象也分开执行。 */
    boolean mixed() {
        return steps.size() > 1;
    }

    /** @return 主、子模型共用的轮次计量键。 */
    long turnId() {
        return turnId;
    }

    /** 只有已完成工具和回执校验的领域子 Agent 可以提交一次。 */
    synchronized void report(String id, String text) {
        checkActive(id);
        verified.add(id);
        if (text != null) {
            reports.put(id, text);
        }
    }

    /** 独立失败只影响该分支。 */
    synchronized void failed(String id, String reason) {
        failures.put(id, reason);
        verified.remove(id);
        reports.remove(id);
        successful.remove(id);
    }

    /** @return 单任务的领域职责，控制和知识动作留在主 Agent。 */
    private DomainAgentRegistry.Role singleRole() {
        if (!finalPass || mixed()) {
            return null;
        }
        Step step = steps.values().iterator().next();
        return step.delegated() ? catalog.require(step.decision().domain()).role() : null;
    }

    /** @return 实际执行角色，绝不以未通过的标签分派。 */
    public String routedAgent() {
        var role = singleRole();
        if (role != null) {
            return role.name();
        }
        return finalPass && mixed() && steps.values().stream().anyMatch(Step::delegated)
                ? "orchestrator" : "main";
    }

    /** @return 只有本地控制和知识查询无需远端分支回执。 */
    private boolean isRemote(Step step) {
        return step.reply() == null && !RouteTools.KNOWLEDGE.equals(step.call().getName());
    }

    /** 区分详情查询与追问，同一领域的两种动作权限不同。 */
    private boolean isDetail(Step step) {
        return step.reply() == null && step.decision().action() == RouteDecision.Action.DETAIL;
    }

    /** 保留获准的追问，避免汇总时遗漏造成下一轮无法补号。 */
    private String includeQuestions(String candidate) {
        String result = candidate;
        for (Step step : steps.values()) {
            if (step.pending() && !result.contains(step.reply())) {
                result += "\n" + step.reply();
            }
        }
        return result;
    }

    /** 失败项不使用模型猜测的内容。知识引用仍由主模型组织。 */
    private String partialAnswer(String candidate) {
        List<String> sections = new ArrayList<>();
        for (Step step : steps.values()) {
            String id = step.call().getId();
            if (!successful.contains(id)) {
                String label = isDetail(step)
                        ? catalog.require(step.decision().domain()).role().label() : "该项";
                sections.add(label + failures.getOrDefault(id, "查询未完成，请稍后重试。"));
            } else if (step.reply() != null) {
                sections.add(step.reply());
            } else if (reports.containsKey(id)) {
                sections.add(reports.get(id));
            } else {
                return includeQuestions(candidate);
            }
        }
        return String.join("\n", sections);
    }

    /** @return 按执行步骤保留重复动作。直接回答无步骤，未验证或失败的步骤不能用空数组代替。 */
    public synchronized List<String> completedActions() {
        if (steps.isEmpty() && rejection == null) {
            return List.of();
        }
        if (!finalPass || !successful.containsAll(steps.keySet())) {
            return null;
        }
        return steps.values().stream().map(this::evaluationAction).toList();
    }

    /** @return 实际已派发或已确认成功的步骤，区分执行失败与没有执行。 */
    public synchronized List<String> attemptedActions() {
        return steps.entrySet().stream().filter(e -> dispatched.contains(e.getKey()) || successful.contains(e.getKey()))
                .map(e -> evaluationAction(e.getValue())).toList();
    }

    /** @param step 已核对的真实步骤
     * @return 控制动作保留原始控制语义，普通工具使用获准动作
     */
    private String evaluationAction(Step step) {
        if (step.pending()) {
            return ASK;
        }
        if (step.reply() != null && step.call().getInput().get(CONTROL_FIELD) instanceof String control) {
            return control;
        }
        return step.decision().action().name();
    }

    /** 单次写入无原文的路由和分支诊断，未开启详细链路诊断时也能定位失败项。 */
    public synchronized void diagnostics(com.fasterxml.jackson.databind.node.ObjectNode root, boolean snapshot) {
        var node = root.putObject("routeV2").put("intent", tags()).put("reason", reason())
                .put("agent", routedAgent()).put("hasSnapshot", snapshot);
        if (!finalPass) {
            return;
        }
        var tasks = node.putArray("tasks");
        for (Step step : steps.values()) {
            String id = step.call().getId();
            String domain = step.decision().domain();
            String role = step.delegated() ? catalog.require(domain).role().name() : "main";
            String mode = step.delegated() ? "DELEGATE" : isRemote(step) ? "DIRECT_TOOL" : "LOCAL";
            tasks.addObject().put("agent", role).put("domain", domain).put("mode", mode)
                    .put("action", step.pending() ? ASK : step.decision().action().name())
                    .put("status", successful.contains(id) ? "OK" : "FAILED");
        }
    }

    /** @return 中间件是否已拒绝整批。 */
    public boolean rejected() {
        return rejection != null;
    }

    /** @return 不含原文和编号的诊断投影。 */
    public String reason() {
        return rejection != null ? rejection : steps.isEmpty() ? "DIRECT" : "ACCEPTED";
    }

    /** @return 有效领域集合，兜底不追加到已有任务。 */
    public String tags() {
        boolean invalid = rejection != null && !UNVERIFIED.equals(rejection) && !PARTIAL.equals(rejection);
        if (invalid || steps.isEmpty()) {
            return "GENERAL";
        }
        return steps.values().stream().map(s -> s.decision().domain()).distinct()
                .collect(Collectors.joining(","));
    }

    /** @return 终态草案。来源不唯一、失权、结果失败或用户看不到追问时禁止沿用。 */
    public synchronized String snapshot(String answer, long now) {
        if (rejection != null || successful.size() != steps.size()
                || steps.values().stream().filter(Step::pending).count() > 1) {
            return null;
        }
        for (Step step : steps.values()) {
            if (step.pending() && !answer.contains(step.reply())) {
                return null;
            }
            if (step.pending()) {
                String domain = step.decision().domain();
                return new RouteSnapshot(RouteSnapshot.VERSION, domain, catalog.require(domain).field(), null,
                        now + config.getPendingSeconds() * 1000L, 0, catalog.contract(domain), null).encode();
            }
        }
        List<Step> details = steps.values().stream().filter(s -> s.reply() == null
                && s.decision().action() == RouteDecision.Action.DETAIL).toList();
        if (details.size() != 1) {
            return null;
        }
        Step only = details.getFirst();
        String id = only.call().getId();
        if (!successful.contains(id) || !dispatched.contains(id)) {
            return null;
        }
        if (only.decision().relation() == RouteDecision.Relation.FOLLOW_UP) {
            return previous.remainingTurns() > 1 && previous.expiresAt() > now
                    ? new RouteSnapshot(RouteSnapshot.VERSION, previous.domain(), null, previous.originTurn(),
                    previous.expiresAt(), previous.remainingTurns() - 1, previous.contract(), previous.originRef()).encode() : null;
        }
        String domain = only.decision().domain();
        String target = only.target();
        String ref = evidence.sourceRef(only.decision(), target);
        return ref == null ? null : new RouteSnapshot(RouteSnapshot.VERSION, domain, null, turnId,
                now + config.getFocusSeconds() * 1000L, config.getFocusTurns(), catalog.contract(domain), ref).encode();
    }
}
