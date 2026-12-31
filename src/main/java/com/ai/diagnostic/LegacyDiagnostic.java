package com.ai.diagnostic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/**
 * 旧版只投影有明确语义和类型的判定、工具和用量。禁止把任意嵌套字段、
 * 复核理由、报文、标题或异常文本引入新版节点。
 * @author ai-cs-platform
 */
public final class LegacyDiagnostic {
    private static final int LIMIT = 64;
    private static final String REASON = "reason";
    private static final java.util.Set<String> FAILURE_CODES =
            java.util.Arrays.stream(com.ai.knowledge.KnowledgeUnavailableException.Reason.values())
                    .map(Enum::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private static final String GUARD = "guard";
    private static final String USAGE = "usage";
    private static final String TOTAL = "total";
    private static final String KNOWLEDGE = "knowledge";
    private static final List<String> REVIEWS = List.of("review", "content_review", "output_recheck");
    private static final List<String> ACTION = List.of("action", "verdict");
    private static final List<String> TOOL = List.of("tool", "state");
    private static final List<String> SEARCH = List.of("tool", "outcome", "decision", "confidence", "reason");
    private static final List<String> MODEL = List.of("model", "stage");
    private static final List<String> NUMBERS = List.of("input", "output", "cached", TOTAL);
    private static final List<String> TIMES = List.of("totalMs", "latencyMs");
    private static final List<String> COUNTS = List.of("elapsed_ms", "elapsedMs", "blockCount", "attempts");

    private LegacyDiagnostic() {
    }

    /** 形状不合约的字段按未知处理，禁止用默认零值表示历史用量。 */
    public static ObjectNode project(JsonNode data) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        JsonNode guard = data.path(GUARD);
        if (guard.isObject()) {
            ObjectNode checked = fields(guard, ACTION, TIMES);
            for (String name : REVIEWS) {
                if (guard.path(name).isObject()) {
                    checked.set(name, fields(guard.path(name), ACTION, TIMES));
                }
            }
            result.set(GUARD, checked);
        }
        entries(data, result, "tools", TOOL, COUNTS);
        entries(data, result, KNOWLEDGE, SEARCH, COUNTS);
        JsonNode usage = data.path(USAGE);
        if (usage.isObject()) {
            ObjectNode measured = result.putObject(USAGE);
            if (usage.path(TOTAL).isObject()) {
                measured.set(TOTAL, fields(usage.path(TOTAL), List.of(), NUMBERS));
            }
            entries(usage, measured, "calls", MODEL, NUMBERS);
        }
        return result;
    }

    /** 数组逐项重建，拒绝标量冒充节点。 */
    private static void entries(JsonNode from, ObjectNode to, String name, List<String> text, List<String> numbers) {
        JsonNode items = from.path(name);
        if (items.isArray()) {
            var array = to.putArray(name);
            for (int i = 0; i < Math.min(items.size(), LIMIT); i++) {
                if (items.get(i).isObject()) {
                    array.add(fields(items.get(i), text, numbers));
                }
            }
        }
    }

    /** 保留受限标识及非负整数，字符串形式的数字不强转。 */
    private static ObjectNode fields(JsonNode source, List<String> text, List<String> numbers) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        for (String key : text) {
            String id = SafeSummary.identifier(source.path(key).textValue());
            if (id == null) {
                continue;
            }
            if (!REASON.equals(key) || FAILURE_CODES.contains(id)) {
                result.put(key, id);
            }
        }
        for (String key : numbers) {
            JsonNode value = source.path(key);
            if (value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0) {
                result.put(key, value.intValue());
            }
        }
        return result;
    }
}
