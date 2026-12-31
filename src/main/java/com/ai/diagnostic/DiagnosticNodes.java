package com.ai.diagnostic;

import com.ai.dto.DiagnosticView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 单次详情读取独占的展示投影。输入已经通过查询白名单，输出只含明确归属的摘要和标量。
 * 不回读业务表，不重放模型或工具，不修改已保存的历史快照。
 * @author ai-cs-platform
 */
public final class DiagnosticNodes {
    private static final String BLOCKS = "blocks";
    private static final String FAILED = "FAILED";
    private static final String STATUS = "status";
    private static final String ERROR_CODE = "[A-Z][A-Z0-9_]{1,63}";
    private static final String MAIN = "main";
    private static final String BRANCH = "branchId";
    private static final String OK = "OK";
    private static final String PASS = "PASS";
    private static final String MODEL_TYPE = "MODEL";
    private static final String HTTP_STATUS = "httpStatus";
    private static final String ATTR = "attributes";
    private static final String SEQ = "seq";
    private static final String PARENT = "parentSeq";
    private static final String TYPE = "type";
    private static final String NAME = "name";
    private static final String NOTE = "note";
    private static final String MODEL = "model";
    private static final String RAG = "RAG";
    private static final String CHOICE = "CHOICE";
    private static final String QUERY = "检索词";
    private static final String PROPOSED = "提议工具";
    private static final String QUESTION = "本轮提问摘要";
    private static final String ANSWER = "最终答复摘要";
    private final DiagnosticView view;
    private final Map<Integer, ObjectNode> nodes = new java.util.LinkedHashMap<>();
    private final Map<Integer, List<ObjectNode>> batches = new HashMap<>(16);
    private final Map<Integer, JsonNode> approvals = new HashMap<>(16);
    private final Map<Integer, List<ObjectNode>> proposals = new HashMap<>(16);
    private final Map<Integer, ObjectNode> retrievals = new HashMap<>(16);
    private final Map<Integer, List<String>> visible = new HashMap<>(16);

    private DiagnosticNodes(DiagnosticView view) {
        this.view = view;
    }

    /** @param view 仅限已经通过授权、过期判断、字段过滤与二次脱敏的 V2 详情 */
    public static void describe(DiagnosticView view) {
        describe(view, view.getDetail());
    }

    /** 每棵树有自己的节点编号空间；不得跨执行代次合并。 */
    public static void describe(DiagnosticView view, JsonNode tree) {
        var projection = new DiagnosticNodes(view);
        projection.index(tree.path("nodes"));
        projection.nodes.values().forEach(projection::describeNode);
    }

    /** 选择只按父节点和本次校验批次归属。并行的同名调用不按名称或查询文本合并。 */
    private void index(JsonNode rows) {
        Map<Integer, List<ObjectNode>> pending = new HashMap<>(16);
        for (var item : rows) {
            if (!(item instanceof ObjectNode row) || !row.path(SEQ).isInt()) {
                continue;
            }
            int seq = row.path(SEQ).asInt();
            int parent = row.path(PARENT).asInt();
            JsonNode attrs = row.path(ATTR);
            nodes.put(seq, row);
            switch (row.path(TYPE).asText()) {
                case CHOICE:
                    pending.computeIfAbsent(parent, key -> new ArrayList<>()).add(row);
                    if (attrs.has("selectedBy")) {
                        proposals.computeIfAbsent(attrs.path("selectedBy").asInt(), key -> new ArrayList<>()).add(row);
                    }
                    break;
                case "VALIDATE":
                    batches.put(seq, pending.getOrDefault(parent, List.of()));
                    if (batches.get(seq).size() == 1 && attrs.path("count").asInt() == 1) {
                        approvals.put(batches.get(seq).getFirst().path(SEQ).asInt(), attrs);
                    }
                    pending.remove(parent);
                    break;
                case RAG:
                    if (attrs.has("choiceSeq")) {
                        retrievals.put(attrs.path("choiceSeq").asInt(), row);
                    }
                    for (var block : attrs.path(BLOCKS)) {
                        if (block.has("modelSeq") && "CONFIRMED".equals(block.path("modelVisible").asText())) {
                            visible.computeIfAbsent(block.path("modelSeq").asInt(), key -> new ArrayList<>())
                                    .add("#" + seq + " [" + block.path("citation").asInt() + "]");
                        }
                    }
                    break;
                default:
                    break;
            }
        }
    }

    /** 只接收单值，避免嵌套报文、空字符串和缺失字段进入可复制数据。 */
    private static void value(ObjectNode target, String label, JsonNode field) {
        boolean scalar = field.isNumber() || field.isBoolean();
        boolean visibleText = field.isTextual() && !field.asText().isBlank();
        if (scalar || visibleText) {
            target.set(label, field);
        }
    }

    private static void text(ObjectNode target, String label, String field) {
        if (field != null && !field.isBlank()) {
            target.put(label, SafeSummary.of(field));
        }
    }

    /** 按轮内序号关联模型、工具与校验，不把直接答复当成未经审核的模型原文。 */
    private void describeNode(ObjectNode row) {
        String type = row.path(TYPE).asText();
        String note = row.at("/attributes/receiptCheck").asText(row.path(NOTE).asText());
        JsonNode a = row.path(ATTR);
        var parent = nodes.get(row.path(PARENT).asInt());
        String model = a.path(MODEL).asText(parent == null ? "" : parent.path(ATTR).path(MODEL).asText());
        row.put("service", DiagnosticFailure.service(type, note, model, row.path(NAME).asText()));
        var in = row.putObject("inputs");
        var out = row.putObject("outputs");
        int seq = row.path(SEQ).asInt();
        switch (type) {
            case "TURN", "LEASE", "QUEUE", "CONTEXT", "GUARD", "ROUTE", "AGENT", "OUTPUT":
                lifecycle(row, in, out);
                break;
            case "DISTILL", "DISTILL_READ", "MEMORY_CHECK", "MEMORY_WRITE", "MEMORY_DB", "EMBED",
                    "MEMORY_INDEX", "MEMORY_CONFIRM", "SUMMARY_SAVE", "MEMORY_KNN", "MEMORY_VERIFY",
                    "MEMORY_INJECT", "SUMMARY_INJECT", "MEMORY_REPLACE":
                memoryStep(type, a, in, out);
                break;
            case "STATE_LOAD", "SHORT_TERM", "STATE_SAVE", "COMPACT", "COMMIT":
                stateStep(type, a, in, out);
                break;
            case MODEL_TYPE, "SMALL_MODEL":
                inference(row, in, out, model);
                break;
            case CHOICE:
                value(in, "决策节点", a.path("selectedBy"));
                value(out, PROPOSED, row.path(NAME));
                value(out, "提交 _intent", a.path("intentProvided"));
                if (approvals.containsKey(seq)) {
                    value(out, "领域", approvals.get(seq).path("domain"));
                    value(out, "动作", approvals.get(seq).path("action"));
                    value(out, "接续关系", approvals.get(seq).path("relation"));
                }
                if (retrievals.containsKey(seq)) {
                    value(out, QUERY, retrievals.get(seq).at("/attributes/query"));
                }
                break;
            case "VALIDATE":
                text(in, "模型", model);
                tools(in, batches.getOrDefault(seq, List.of()));
                value(out, "通过动作数", a.path("count"));
                out.put("授权结果", OK.equals(row.path(STATUS).asText()) ? "通过"
                        : FAILED.equals(row.path(STATUS).asText()) ? "拒绝" : "未确认");
                break;
            case RAG, "HTTP", "TOOL", "MCP":
                execution(row, in, out, parent);
                break;
            default:
                value(in, "候选数", a.path("candidates"));
                value(in, "输入 Token", a.path("input"));
                value(in, "预算上限", a.path("limit"));
                value(out, "注入记忆数", a.path("memoryCount"));
                value(out, "摘要条数", a.path("count"));
                value(out, "恢复消息数", a.path("restored"));
                value(out, "裁剪消息数", a.path("removed"));
        }
        if (FAILED.equals(row.path(STATUS).asText())) {
            String cause = DiagnosticFailure.cause(type, note);
            if (a.path(HTTP_STATUS).isInt()) {
                cause += "（HTTP " + a.path(HTTP_STATUS).intValue() + "）";
            }
            row.put("cause", cause);
            row.put("impact", DiagnosticFailure.impact(type, note, in));
            value(out, "失败原因", row.path("cause"));
            if (note.matches(ERROR_CODE)) {
                out.put("错误码", note);
            }
        } else if (!note.equals(row.path(STATUS).asText())) {
            text(out, "结论", note);
        }
        value(out, "状态", row.path(STATUS));
    }

    /** 仅以记录的结构化编号关联记忆和来源，常规快照不存原文与向量。 */
    private void memoryStep(String type, JsonNode a, ObjectNode in, ObjectNode out) {
        value(in, "向量模型", a.path("model"));
        value(in, "成功对话轮数", a.path("historyTurns"));
        value(in, "历史失败次数", a.path("retryCount"));
        value(in, "召回上限", a.path("topK"));
        value(in, "最低相关分", a.path("minScore"));
        value(out, "候选最高分", a.path("topScore"));
        value(out, "检索相关分", a.path("score"));
        value(in, "来源会话", a.path("sourceSession"));
        value(in, "来源轮次", a.path("sourceTurn"));
        value(in, "被替代记忆", a.path("replacedId"));
        value(out, "向量维度", a.path("dimensions"));
        value("MEMORY_DB".equals(type) ? out : in, "记忆编号", a.path("memoryId"));
        value("DISTILL_READ".equals(type) ? out : in, "摘要编号", a.path("summaryId"));
        value(out, "注入顺序", a.path("rank"));
        value(out, "候选数", a.path("candidates"));
        value(out, "通过条数", a.path("count"));
        value(out, "已排除", a.path("removed"));
        value(out, "实际写入条数", a.path("memoryCount"));
        value(out, "处理结果", a.path("decision"));
    }

    /** 区分 SDK 上下文计数、Redis 状态版本与 MySQL 业务提交。 */
    private void stateStep(String type, JsonNode a, ObjectNode in, ObjectNode out) {
        switch (type) {
            case "STATE_LOAD":
                value(out, "会话版本", a.path("priorVersion"));
                value(out, "历史消息数", a.path("historyMessages"));
                break;
            case "SHORT_TERM", "STATE_SAVE", "COMPACT":
                value(in, "上下文消息数", a.path("messages"));
                value(in, "写入前版本", a.path("priorVersion"));
                value(in, "压缩前估算 Token", a.path("input"));
                value(out, "历史消息数", a.path("historyMessages"));
                value(out, "写回版本", a.path("savedVersion"));
                value(out, "压缩后消息数", a.path("count"));
                break;
            case "COMMIT":
                value(in, "含接续快照", a.path("hasSnapshot"));
                text(out, "轮次终态", view.getStatus());
                break;
            default:
                break;
        }
    }

    /** 仅用业务终态的脱敏摘要。中断及安全替换不回显原始生成内容。 */
    private void lifecycle(ObjectNode row, ObjectNode in, ObjectNode out) {
        JsonNode a = row.path(ATTR);
        switch (row.path(TYPE).asText()) {
            case "TURN":
                text(in, QUESTION, view.getQuestion());
                text(in, "会话", view.getSessionId());
                text(out, ANSWER, view.getAnswer());
                text(out, "交付", view.getDelivery());
                break;
            case "LEASE", "CONTEXT":
                text(in, "会话", view.getSessionId());
                value(out, "历史轮数", a.path("historyTurns"));
                break;
            case "QUEUE":
                text(in, "轮次", view.getTurnId());
                break;
            case "GUARD":
                text(in, QUESTION, view.getQuestion());
                value(out, "命中规则数", a.path("hits"));
                break;
            case "ROUTE":
                text(in, QUESTION, view.getQuestion());
                value(out, "本轮最终路由判定", view.getDetail().at("/routeV2/reason"));
                value(out, "本轮保留快照", view.getDetail().at("/routeV2/hasSnapshot"));
                break;
            case "AGENT":
                if (MAIN.equals(row.path(BRANCH).asText())) {
                    text(in, QUESTION, view.getQuestion());
                    if (OK.equals(row.path(STATUS).asText())) {
                        text(out, ANSWER, view.getAnswer());
                    }
                }
                value(in, "使用模型", a.path(MODEL));
                value(in, "关联选择", a.path("choiceSeq"));
                value(out, "意图", a.path("intent"));
                break;
            case "OUTPUT":
                if (PASS.equals(row.path(NOTE).asText())) {
                    text(in, "通过审核的答复摘要", view.getAnswer());
                }
                text(out, ANSWER, view.getAnswer());
                break;
            default:
                break;
        }
    }

    /** 仅在同轮模型发起的动作或可见性已经核实时展示对应值。 */
    private void inference(ObjectNode row, ObjectNode in, ObjectNode out, String model) {
        int seq = row.path(SEQ).asInt();
        JsonNode a = row.path(ATTR);
        text(in, "模型", model);
        if (MODEL_TYPE.equals(row.path(TYPE).asText()) && MAIN.equals(row.path(BRANCH).asText())) {
            text(in, QUESTION, view.getQuestion());
        }
        value(in, "消息数", a.path("messages"));
        value(in, "过滤的历史工具消息数", a.path("removed"));
        value(in, "可用工具数", a.path("availableTools"));
        value(in, "输入 Token", a.path("input"));
        value(in, "缓存 Token", a.path("cached"));
        if (visible.containsKey(seq)) {
            text(in, "已确认的检索依据", String.join("、", visible.get(seq)));
        }
        value(out, "输出 Token", a.path("output"));
        value(out, "请求次数", a.path("attempts"));
        tools(out, proposals.getOrDefault(seq, List.of()));
        if (visible.containsKey(seq) && OK.equals(row.path(STATUS).asText())) {
            text(out, "关联的最终答复摘要", view.getAnswer());
        }
    }

    /** 单项有唯一工具可归属，多项只显示候选集合，不猜测哪一个出错。 */
    private static void tools(ObjectNode target, List<ObjectNode> choices) {
        if (!choices.isEmpty()) {
            text(target, PROPOSED, choices.stream().map(c -> c.path(NAME).asText()).collect(Collectors.joining("、")));
            if (choices.size() == 1) {
                value(target, "提交 _intent", choices.getFirst().at("/attributes/intentProvided"));
            }
        }
    }

    /** HTTP 尝试只继承其父检索的词，不从相邻检索或当前配置补历史值。 */
    private void execution(ObjectNode row, ObjectNode in, ObjectNode out, ObjectNode parent) {
        JsonNode a = row.path(ATTR);
        value(in, "关联选择", a.path("choiceSeq"));
        switch (row.path(TYPE).asText()) {
            case RAG:
                value(in, QUERY, a.path("query"));
                value(out, "置信度", a.path("confidence"));
                value(out, "返回块数", a.path("blockCount"));
                value(out, "截断", a.path("truncated"));
                value(out, "丢弃块数", a.path("droppedBlocks"));
                break;
            case "HTTP":
                if (parent != null && RAG.equals(parent.path(TYPE).asText())) {
                    value(in, QUERY, parent.at("/attributes/query"));
                }
                value(in, "尝试序号", a.path("attempt"));
                value(out, "HTTP 状态码", a.path(HTTP_STATUS));
                value(in, "topK", a.path("topK"));
                value(in, "检索预算", a.path("budget"));
                value(in, "超时上限（ms）", a.path("timeoutMs"));
                value(out, "返回块数", a.path("blockCount"));
                value(out, "判定", a.path("decision"));
                break;
            default:
                value(in, "工具", row.path(NAME));
                value(out, "回执状态", a.path("state"));
                value(out, "回执核验", a.path("verified"));
        }
    }
}
