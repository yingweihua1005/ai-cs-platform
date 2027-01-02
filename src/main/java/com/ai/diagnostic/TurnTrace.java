package com.ai.diagnostic;

import com.ai.config.DiagnosticSettings;
import com.ai.entity.Turn;
import com.ai.knowledge.KnowledgePackResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一次执行独占的采集器。异步边界显式传 Span，线程作用域只用于同步兼容接口。
 * 短临界区保护轮内序号、属性和封存，绝不持锁等待网络或数据库。
 * @author ai-cs-platform
 */
public final class TurnTrace {
    /** 属性平铺为受控标量，调用方即使误传完整报文也不能进入快照。 */
    private static final Set<String> ALLOWED_ATTRIBUTES = Set.of("availableTools", "blockCount", "cached",
            "callId", "candidates", "choiceSeq", "confidence", "count", "droppedBlocks", "historyTurns",
            "hits", "input", "intent", "limit", "memoryCount", "messages", "model", "output", "query",
            "removed", "restored", "selectedBy", "state", "truncated", "stage", "attempts", "total",
            "intentProvided", "domain", "action", "relation", "attempt", "topK", "budget", "timeoutMs", "httpStatus", "receiptCheck",
            "verified", "decision", "historyMessages", "priorVersion", "savedVersion", "hasSnapshot",
            "memoryId", "summaryId", "dimensions", "sourceSession", "retryCount", "rank", "replacedId", "sourceTurn",
            "minScore", "topScore", "score");
    private static final String TRACE_PATTERN = "[a-fA-F0-9]{32}";
    private static final String NORMAL = "NORMAL";
    private static final String ROUTE = "routeV2";
    private static final String FAILED = "FAILED";
    private static final String INTERRUPTED = "INTERRUPTED";
    private static final String BLOCK = "BLOCK";
    private static final String INPUT_ACTION = "/guard/action";
    private static final String OUTPUT_ACTION = "/guard/output_recheck/action";
    private static final int MAX_REFERENCES = 64;
    private static final String ATTRIBUTES = "attributes";
    private static final String TYPE = "type";
    private static final String TOOL = "TOOL";
    private static final String CALL_ID = "callId";
    private static final String BLOCKS = "blocks";
    private static final int ENCODE_PASSES = 4;
    private static final String ELAPSED = "elapsedMs";
    private static final int MAX_ATTRIBUTES = 98304;
    private static final ThreadLocal<Span> CURRENT = new ThreadLocal<>();
    private static final Pattern REFERENCE = Pattern.compile("\\[(\\d{1,5})]");
    private static final Pattern CODE = Pattern.compile("(?s)\u0060\u0060\u0060.*?\u0060\u0060\u0060|\u0060[^\u0060]*\u0060");
    private static final String KEY = TurnTrace.class.getName();
    private final long start;
    private final DiagnosticSettings settings;
    private final MeterRegistry metrics;
    private final Turn turn;
    private final String executionId;
    private final ModelMessages modelMessages;

    /** 独立于常规诊断，封存后仅交给加密写入器。 */
    public ModelMessages modelMessages() {
        return modelMessages;
    }
    private final ObjectNode detail = JsonNodeFactory.instance.objectNode();
    private final ArrayNode nodes = detail.putArray("nodes");
    private final Span root;
    private final Map<String, List<String>> queries = new HashMap<>(8);
    /** 同一轮的不同专员可能收到相同 SDK 调用号。只有同一父节点下的动作才能关联。 */
    private record Selection(int parent, String id) {
    }

    private final Map<Selection, Integer> choices = new HashMap<>(8);
    private final Map<String, List<ObjectNode>> returned = new HashMap<>(8);
    /** 仅本次评测轮的冻结词库，随轮次上下文释放。 */
    @lombok.Getter
    @lombok.Setter
    private com.ai.guard.GuardWordMatcher evaluationMatcher;
    /** 本轮实际传输计数。普通轮次不分配。 */
    @lombok.Getter
    @lombok.Setter
    private EvaluationUsage evaluationUsage;
    /** 只在本轮内传播，独立于是否采集模型报文或上报用量。 */
    @lombok.Setter
    private volatile Runnable permission;
    private boolean sealed;
    private int dropped;
    private int attributeBytes;

    /** 起点在入口受理时取得，持久化成功后才创建本轮采集器。 */
    public TurnTrace(Turn turn, long start, DiagnosticSettings settings, MeterRegistry metrics) {
        this.turn = turn;
        executionId = turn.getExecutionId();
        modelMessages = settings.modelAllowed(turn.getTenantId(), turn.getUserId()) ? new ModelMessages() : null;
        this.start = start;
        this.settings = settings;
        this.metrics = metrics;
        root = add(null, "TURN", "对话处理", "main", 0);
        detail.put("schemaVersion", 2);
        detail.put("executionId", turn.getExecutionId());
        String requestId = com.ai.common.TraceContext.currentTraceId();
        // 只允许标准追踪标识，不将任意调用方请求头保存到诊断中。
        if (requestId != null && requestId.matches(TRACE_PATTERN)) {
            detail.put("requestTraceId", requestId);
        }
    }

    /** 会话任务没有业务轮次，使用独立的根、单调时钟和执行代次。 */
    private TurnTrace(com.ai.entity.Session session, DiagnosticSettings settings, MeterRegistry metrics) {
        start = System.nanoTime();
        this.settings = settings;
        this.metrics = metrics;
        turn = null;
        executionId = java.util.UUID.randomUUID().toString();
        modelMessages = settings.modelAllowed(session.getTenantId(), session.getUserId()) ? new ModelMessages() : null;
        root = add(null, "DISTILL", "会话关闭后蒸馏", "session", 0);
        detail.put("schemaVersion", 2).put("executionId", executionId)
                .put("startedAt", java.time.LocalDateTime.now().withNano(0).toString());
    }

    /** 为实际进入调度的会话创建采集器，不重开已封存的回答。 */
    public static TurnTrace distillation(com.ai.entity.Session session, DiagnosticSettings settings, MeterRegistry metrics) {
        return new TurnTrace(session, settings, metrics);
    }

    /** 仅封存后台任务的真实事件，异常未返回的步骤不标成功。 */
    public synchronized String sealSession(String status, String note) {
        if (turn != null || sealed) {
            throw new IllegalStateException("无效的会话封存");
        }
        root.finish(status, note);
        sealed = true;
        for (JsonNode n : nodes) {
            if (!n.has(ELAPSED)) {
                ((ObjectNode) n).put("status", FAILED).put("note", "该步骤未正常返回");
            }
        }
        detail.put("totalMs", root.node.path(ELAPSED).asLong());
        return encode();
    }

    /** 仅用于当前请求的上下文传播，不作为授权来源。 */
    public String generation() {
        return executionId;
    }

    public Span root() {
        return root;
    }

    /** 从 SDK 上下文读取显式传播的父节点，离线调用不建立诊断。 */
    public static Span from(RuntimeContext context) {
        return context != null && context.get(KEY) instanceof Span span ? span : Span.NONE;
    }

    /** 读取同步调用父节点。 */
    public static Span current() {
        Span span = CURRENT.get();
        return span == null ? Span.NONE : span;
    }

    /** 轮内待确认材料只按工具调用与完整输出的联合指纹匹配，不进入诊断 JSON。 */
    private final Map<String, String> waitingEvidence = new HashMap<>(8);
    /** 同一材料多次被模型读取只计一次，保留首次可见顺序。 */
    private final Set<String> confirmedEvidence = new LinkedHashSet<>();

    /** @return 当轮实际进入模型的知识正文，缺失时返回空值。 */
    public synchronized String evidence() {
        return confirmedEvidence.isEmpty() ? null : String.join("\n\n", confirmedEvidence);
    }

    /** 计算当轮工具输出指纹，避免把不同调用的相同片段混用。 */
    private static String fingerprint(String text) {
        try {
            var sha = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(sha.digest(text.strip().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException missing) {
            throw new IllegalStateException("当前 JDK 缺少 SHA-256", missing);
        }
    }

    /** 用完整工具块检验后续推理的可见性，同内容多次返回不做强关联。 */
    public void visible(String callId, String text, int target) {
        if (callId == null || text == null || text.isEmpty()) {
            return;
        }
        String key = fingerprint(callId) + fingerprint(text);
        synchronized (this) {
            List<ObjectNode> matches = returned.get(key);
            if (!sealed && matches != null && matches.size() == 1) {
                String packed = waitingEvidence.remove(key);
                if (packed != null) {
                    confirmedEvidence.add(packed);
                }
                for (var b : matches.getFirst().path(ATTRIBUTES).path(BLOCKS)) {
                    ((ObjectNode)b).put("modelVisible", "CONFIRMED").put("modelSeq", target);
                }
            }
        }
    }

    /** 真实受理时已经完成的阶段按同一时钟补入，不用业务提交时间倒推。 */
    public void admission(long begin, long end) {
        if (begin >= start && end >= begin) {
            Span lease = add(root, "LEASE", "会话租约", "main", TimeUnit.NANOSECONDS.toMillis(begin - start));
            if (lease.node != null) {
                lease.node.put(ELAPSED, TimeUnit.NANOSECONDS.toMillis(end - begin))
                        .put("status", "OK").put("note", "已获得执行权");
            }
        }
    }

    /** 从受理到当前进程第一次对外写出，跨实例补偿不推算。 */
    public long elapsed() {
        return now();
    }

    /** 单调时钟避免系统时间跳变。 */
    private long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** 轮内序号严格递增，节点满时放弃整条新分支。 */
    private synchronized Span add(Span parent, String type, String name, String branch, long offset) {
        boolean suppressed = !settings.isCapture() && parent != null;
        if (sealed || suppressed || nodes.size() >= settings.getNodes()) {
            dropped++;
            return Span.NONE;
        }
        ObjectNode node = nodes.addObject();
        node.put("seq", nodes.size());
        if (parent != null) {
            node.put("parentSeq", parent.seq());
        }
        // task- 是应用内部的数字分支号，不能被通用凭据规则中的 sk- 子串误伤。
        node.put("branchId", SafeSummary.branch(branch));
        node.put(TYPE, type).put("name", SafeSummary.of(name)).put("startOffsetMs", offset);
        node.put("status", "RUNNING");
        return new Span(this, node);
    }

    /** 只合并受信任的结构化诊断投影，轮次不匹配时拒绝。 */
    public synchronized boolean merge(long id, Consumer<ObjectNode> operation) {
        if (sealed || turn == null || turn.getId() != id || !settings.isCapture()) {
            return false;
        }
        operation.accept(detail);
        return true;
    }

    /** 仅第一次有效正文产生首段时间。 */
    public synchronized void first(String field, String value) {
        if (!sealed && !detail.has(field) && value != null && !value.isBlank()) {
            detail.put(field, now());
        }
    }

    /** 将同类实际调用按时间区间并集统计，第二项为累计时长。 */
    public static long[] intervals(List<long[]> ranges) {
        long end = 0;
        long wall = 0;
        long sum = 0;
        for (long[] interval : ranges.stream().sorted(Comparator.comparingLong(a -> a[0])).toList()) {
            wall += Math.max(0L, interval[1] - Math.max(end, interval[0]));
            sum += interval[1] - interval[0];
            end = Math.max(end, interval[1]);
        }
        return new long[]{wall, sum};
    }

    /** 冻结快照，只有胜出的终态线程可执行。耗时计算和编码在临界区之外。 */
    public Snapshot seal(String status, String answer) {
        long total;
        synchronized (this) {
            if (sealed) {
                throw new IllegalStateException("重复封存");
            }
            total = now();
            root.finish(status, status);
            sealed = true;
            for (JsonNode n : nodes) {
                if (!n.has(ELAPSED)) {
                    ((ObjectNode)n).put("status", "INCOMPLETE").put("reasonCode", "SEALED");
                }
            }
            returned.clear();
            waitingEvidence.clear();
            confirmedEvidence.clear();
            queries.clear();
            choices.clear();
            String answerType = NORMAL;
            if (FAILED.equals(status)) {
                answerType = "FALLBACK";
            } else if (INTERRUPTED.equals(status)) {
                answerType = "INTERRUPTED";
            } else if (BLOCK.equals(detail.at(INPUT_ACTION).asText())
                    || BLOCK.equals(detail.at(OUTPUT_ACTION).asText())) {
                answerType = "BLOCKED";
            }
            // 业务正常结束也可能拒绝了动作，不能将工具失败等同于整轮失败。
            if (NORMAL.equals(answerType) && detail.has(ROUTE)) {
                String reason = detail.at("/routeV2/reason").asText();
                switch (reason) {
                    case "PARTIAL_FAILURE":
                        answerType = "PARTIAL_ANSWER";
                        break;
                    case "UNVERIFIED_RESULT":
                        answerType = "UNVERIFIED";
                        break;
                    case "DIRECT":
                    case "CHAT":
                    case "ACCEPTED":
                        answerType = NORMAL;
                        break;
                    default:
                        answerType = "CLARIFY";
                }
            }
            detail.put("answerType", answerType);
            detail.put("totalMs", total).put("dropped", dropped);
        }
        aggregate();
        references(answer);
        return new Snapshot(total, encode(), SafeSummary.of(turn.getUserMessage()), SafeSummary.of(answer));
    }

    /** 不将父步骤耗时重复加到实际请求上。 */
    private void aggregate() {
        Map<String, List<long[]>> ranges = new HashMap<>(16);
        for (JsonNode n : nodes) {
            if (n.has(ELAPSED)) {
                long left = n.path("startOffsetMs").asLong();
                ranges.computeIfAbsent(n.path(TYPE).asText(), k -> new ArrayList<>())
                        .add(new long[]{left, left + n.path(ELAPSED).asLong()});
            }
        }
        ObjectNode byType = detail.putObject("durations");
        ranges.forEach((key, values) -> {
            long[] pair = intervals(values);
            byType.putObject(key).put("wallMs", pair[0]).put("cumulativeMs", pair[1]);
        });
    }

    /** 只关联最终可见编号。缺少完整观测时不将缺失判成越界。 */
    private void references(String answer) {
        Matcher m = REFERENCE.matcher(CODE.matcher(answer == null ? "" : answer).replaceAll(""));
        Set<Integer> seen = new LinkedHashSet<>();
        ArrayNode refs = detail.putArray("references");
        while (m.find() && seen.size() < MAX_REFERENCES) {
            int number = Integer.parseInt(m.group(1));
            if (!seen.add(number)) {
                continue;
            }
            ObjectNode reference = refs.addObject().put("citation", number);
            ArrayNode candidates = reference.putArray("candidates");
            for (JsonNode node : nodes) {
                for (JsonNode block : node.path(ATTRIBUTES).path(BLOCKS)) {
                    if (block.path("citation").asInt() == number) {
                        candidates.addObject().put("seq", node.path("seq").asInt()).set("block", block);
                    }
                }
            }
            String state = candidates.isEmpty() ? "MISSING" : "MATCHED";
            if (dropped > 0) {
                state = "UNKNOWN";
            }
            reference.put("state", candidates.size() > 1 ? "AMBIGUOUS" : state);
        }
    }

    /** 按真实 UTF-8 字节逐级裁剪，保留失败节点和祖先，避免断裂引用。 */
    private String encode() {
        if (dropped > 0) {
            metrics.counter("aics.diagnostic.truncated").increment();
        }
        for (int step = 0; step < ENCODE_PASSES; step++) {
            detail.put("completeness", step == 0 && dropped == 0 ? "COMPLETE" : "PARTIAL");
            String json = detail.toString();
            if (json.getBytes(StandardCharsets.UTF_8).length <= settings.getBytes()) {
                return json;
            }
            if (step == 0 && dropped == 0) {
                metrics.counter("aics.diagnostic.truncated").increment();
            }
            detail.put("truncated", true);
            if (step == 0) {
                detail.remove(List.of("tools", "knowledge", "subtasks", "usage"));
                nodes.forEach(n -> {
                    if (!"RAG".equals(n.path(TYPE).asText())) {
                        ((ObjectNode)n).remove(ATTRIBUTES);
                    }
                });
            } else if (step == 1) {
                Set<Integer> keep = new LinkedHashSet<>();
                for (int i = nodes.size() - 1; i > 0; i--) {
                    JsonNode n = nodes.get(i);
                    if (keep.contains(n.path("seq").asInt()) || !"OK".equals(n.path("status").asText())
                            || "RAG".equals(n.path(TYPE).asText())) {
                        keep.add(n.path("parentSeq").asInt());
                    } else {
                        nodes.remove(i);
                    }
                }
            } else {
                detail.retain("schemaVersion", "totalMs", "truncated", "dropped", "executionId");
                detail.putArray("nodes").add(root.node);
            }
        }
        throw new IllegalStateException("最小诊断超过字节上限");
    }

    /** 进程丢失时仅补记有证据的状态，禁止反推旧时间轴和用户原文。 */
    public static Snapshot recoverySnapshot() {
        return new Snapshot(0,
                "{\"schemaVersion\":2,\"completeness\":\"RECOVERED\",\"nodes\":[]}", "", "");
    }

    /** 不含用户原文，供有界写线程一次性落库。 */
    public record Snapshot(long totalMs, String json, String question, String answer) {
    }

    /** 只持有轮内引用，跨线程共享时所有写入由所属采集器串行化。 */
    public static final class Span {
        private static final Span NONE = new Span(null, null);
        private final TurnTrace trace;
        private final ObjectNode node;
        private final int sequence;
        private final int parentSequence;
        private final String branchId;
        private String linkedCall;
        private final com.ai.agent.VersionRecorder versions;

        /** @return 只附加本轮版本载体，不启用原文调试或扩大原有诊断权限。 */
        public Scope withVersions(com.ai.agent.VersionRecorder recorder) {
            return new Span(this, recorder, "main").enter();
        }

        /** 没有 Trace 节点时仍沿用 SDK 上下文传递轮内记录器。 */
        private Span(Span original, com.ai.agent.VersionRecorder recorder, String branch) {
            trace = original.trace;
            node = original.node;
            sequence = original.sequence;
            parentSequence = original.parentSequence;
            branchId = branch;
            versions = recorder;
        }

        /** @return 仅按显式阶段登记，未启用版本采集时无写入。 */
        public com.ai.agent.VersionRecorder.Call versionCall(String stage, String... keys) {
            return versions == null ? com.ai.agent.VersionRecorder.Call.disabled()
                    : versions.call(branchId, sequence, stage, keys);
        }

        private Span(TurnTrace trace, ObjectNode node) {
            versions = null;
            this.trace = trace;
            this.node = node;
            parentSequence = node == null ? 0 : node.path("parentSeq").asInt();
            sequence = node == null ? 0 : node.path("seq").asInt();
            branchId = node == null ? "" : node.path("branchId").asText();
        }

        /** 未配置或节点超限时不读取正文。 */
        public ModelMessages.Attempt modelRequest(String body) {
            return trace == null || trace.modelMessages == null ? null : trace.modelMessages.start(sequence, body);
        }

        /** 模型传输前核验授权并登记请求序号。 */
        public EvaluationUsage.Call evaluationCall(String stage, String model) {
            return trace == null || trace.evaluationUsage == null ? null : trace.evaluationUsage.start(stage, model);
        }

        /** 缺失身份时专用部署一律禁止传输。 */
        public void authorize(boolean required) {
            com.ai.service.EvaluationAuthorization.check(required, trace == null ? null : trace.permission);
        }

        /** 当前节点在本轮的连续序号。 */
        public int seq() {
            return sequence;
        }

        public TurnTrace trace() {
            return trace;
        }

        /** 将当前分支父节点交给 SDK，身份仍由原链路维护。 */
        public void propagate(RuntimeContext context) {
            context.put(KEY, this);
        }

        /** 显式安装、恢复执行作用域，支持线程池复用和嵌套。 */
        public Scope enter() {
            Span prior = CURRENT.get();
            CURRENT.set(this);
            return () -> {
                if (prior == null) {
                    CURRENT.remove();
                } else {
                    CURRENT.set(prior);
                }
            };
        }

        public Span child(String type, String name) {
            return branch(type, name, branchId);
        }

        public Span branch(String type, String name, String branch) {
            Span child = trace == null ? NONE : trace.add(this, type, name, branch, trace.now());
            return versions == null ? child : new Span(child, versions, SafeSummary.branch(branch));
        }

        /** 输出仅允许已知名称的普通字段，拒绝传入工具报文。 */
        public Span attr(String key, Object value) {
            if (trace == null || value == null || key == null || !ALLOWED_ATTRIBUTES.contains(key)) {
                return this;
            }
            JsonNode safe;
            if (value instanceof Float || value instanceof Double) {
                // 向量相关性是小数。条目及会话号继续保留整数，避免精度损失。
                double score = ((Number) value).doubleValue();
                if (!Double.isFinite(score)) {
                    return this;
                }
                safe = JsonNodeFactory.instance.numberNode(score);
            } else if (value instanceof Number number) {
                safe = JsonNodeFactory.instance.numberNode(number.longValue());
            } else if (value instanceof Boolean flag) {
                safe = JsonNodeFactory.instance.booleanNode(flag);
            } else if (value instanceof String text) {
                safe = JsonNodeFactory.instance.textNode(SafeSummary.of(text));
            } else {
                return this;
            }
            synchronized (trace) {
                if (!trace.sealed && !node.has(ELAPSED)) {
                    trace.attributeBytes += safe.toString().getBytes(StandardCharsets.UTF_8).length;
                    if (trace.attributeBytes <= MAX_ATTRIBUTES) {
                        node.withObject("/attributes").set(key, safe);
                    } else {
                        trace.dropped++;
                    }
                }
            }
            return this;
        }

        /** 选择事件用 SDK 调用号配对，保留关联序号，服务端不维护工具清单。 */
        public void selected(String callId) {
            if (trace != null && callId != null) {
                synchronized (trace) {
                    if (!trace.sealed) {
                        // SDK 原始调用号仅在当前执行上下文配对，持久化与展示使用当轮选择序号。
                        trace.choices.put(new Selection(parentSequence, callId), seq());
                        attr(CALL_ID, "call-" + seq());
                    }
                }
            }
        }

        /** V2 校验通过才登记知识工具的查询指纹。相同参数有多个来源时不猜测。 */
        public void approvedQuery(String query, String callId) {
            if (trace != null && query != null && callId != null) {
                String key = fingerprint(query);
                synchronized (trace) {
                    if (!trace.sealed) {
                        trace.queries.computeIfAbsent(key, ignored -> new ArrayList<>()).add(callId);
                    }
                }
            }
        }

        public void linkQuery(String query) {
            if (trace != null && query != null) {
                String key = fingerprint(query);
                synchronized (trace) {
                    var hits = trace.queries.get(key);
                    if (hits != null && hits.size() == 1) {
                        linkCall(hits.getFirst());
                    }
                }
            }
        }

        /** 关联调用不改变父级，避免工具在模型结束后执行导致时间区间越界。 */
        public void linkCall(String id) {
            if (trace != null && id != null) {
                synchronized (trace) {
                    linkedCall = fingerprint(id);
                    Integer choice = trace.choices.get(new Selection(parentSequence, id));
                    if (choice != null && !trace.sealed) {
                        // 直调工具的 MCP 子节点沿用同一选择，只在本工具及相同调用号范围内继承。
                        if (TOOL.equals(node.path(TYPE).asText())) {
                            trace.choices.put(new Selection(seq(), id), choice);
                        }
                        attr(CALL_ID, "call-" + choice).attr("choiceSeq", choice);
                    }
                }
            }
        }

        /** 仅登记输出指纹，供没有可作答知识的调用使用。
         * @param text 实际工具输出
         */
        public void returned(String text) {
            returned(text, null);
        }

        /** 暂存检索实际返回的原文，只有后续模型确实收到完整返回时才采纳。
         * @param text 完整工具输出
         * @param packed 原始带编号知识正文，被拦截或无结果时为空
         */
        public void returned(String text, String packed) {
            if (trace != null) {
                // SDK DefaultToolResultConverter 会将 String 序列化为 JSON 字符串。
                // 必须同时匹配当前工具调用和完整输出，历史轮次同文内容不能确认本轮可见性。
                String encoded = JsonNodeFactory.instance.textNode(text).toString();
                String key = fingerprint(encoded);
                synchronized (trace) {
                    if (!trace.sealed && linkedCall != null) {
                        if (packed != null && !packed.isBlank() && text.contains(packed)) {
                            trace.waitingEvidence.put(linkedCall + key, packed);
                        }
                        trace.returned.computeIfAbsent(linkedCall + key, ignored -> new ArrayList<>()).add(node);
                    }
                }
            }
        }

        /** 只保留块定位信息。正文、标题、片段均不入诊断节点。 */
        public void blocks(List<KnowledgePackResult.Block> blocks) {
            if (trace == null || blocks == null) {
                return;
            }
            synchronized (trace) {
                if (trace.sealed) {
                    return;
                }
                ArrayNode list = node.withObject("/attributes").putArray(BLOCKS);
                for (var b : blocks) {
                    if (list.size() >= 32 || trace.attributeBytes + 512 > MAX_ATTRIBUTES) {
                        trace.dropped++;
                        break;
                    }
                    trace.attributeBytes += 512;
                    list.addObject().put("citation", b.citation()).put("documentId", identifier(b.documentId()))
                            .put("chunkId", identifier(b.chunkId())).put("modelVisible", "UNKNOWN");
                }
            }
        }

        /** 结构化 ID 仅接受限定字符。 */
        private static String identifier(String id) {
            return SafeSummary.identifier(id);
        }

        /** 结束幂等，迟到信号不改已封存快照。 */
        public void finish(String status, String note) {
            if (trace == null) {
                return;
            }
            synchronized (trace) {
                if (trace.sealed) {
                    trace.metrics.counter("aics.diagnostic.late").increment();
                } else if (!node.has(ELAPSED)) {
                    node.put("status", status).put("note", SafeSummary.of(note));
                    node.put(ELAPSED, trace.now() - node.path("startOffsetMs").asLong());
                }
            }
        }
    }

    /** 无 checked exception 的作用域。 */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        /** 恢复上层上下文。 */
        @Override
        void close();
    }
}
