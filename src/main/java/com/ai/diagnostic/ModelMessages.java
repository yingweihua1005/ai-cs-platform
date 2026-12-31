package com.ai.diagnostic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 单轮临时报文。只看最终消息和返回的首选项，绝不读取 HTTP 头或异常正文。
 * 统计输入与流事件的字节预算，按订阅独立合并分片，封存后拒绝迟到数据。
 * @author ai-cs-platform
 */
public final class ModelMessages {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CALL_LIMIT = 256 * 1024;
    private static final int TURN_LIMIT = 4 * CALL_LIMIT;
    private static final int MAX_ATTEMPTS = 64;
    private static final String MESSAGES = "messages";
    private static final String CALLS = "tool_calls";
    private static final String CONTENT = "content";
    private static final String ROLE = "role";
    private static final String FUNCTION = "function";
    private static final String FINISH = "finish_reason";
    private static final String LIMIT = "LIMIT";
    private static final List<String> MESSAGE_FIELDS = List.of(ROLE, CONTENT, "name", "tool_call_id",
            CALLS, "function_call", "refusal");
    private static final List<String> TOOL_FIELDS = List.of("id", "type");
    private static final String DONE = "[DONE]";
    private static final String MESSAGE = "message";
    private static final String INVALID = "INVALID";
    private final List<Attempt> attempts = new ArrayList<>();
    private int bytes;
    private boolean closed;

    /** 每次实际 HTTP 尝试独立记录，重试不能拼入上次的半截输出。 */
    public synchronized Attempt start(int sequence, String body) {
        if (closed || attempts.size() >= MAX_ATTEMPTS) {
            return null;
        }
        Attempt attempt = new Attempt(sequence);
        attempts.add(attempt);
        attempt.read(body, true);
        return attempt;
    }

    /** 只在成功写入常规快照之后调用，不把临时原文拼入常规快照。 */
    public synchronized ObjectNode freeze() {
        closed = true;
        ObjectNode nodes = JSON.createObjectNode();
        for (Attempt attempt : attempts) {
            nodes.withArray(Integer.toString(attempt.sequence)).add(attempt.result());
        }
        attempts.clear();
        return nodes;
    }

    /** 消息只保留接口可见字段，正文、工具参数和关联编号保持原值。 */
    private static ObjectNode message(JsonNode source) {
        ObjectNode value = JSON.createObjectNode();
        for (String key : MESSAGE_FIELDS) {
            if (source.has(key)) {
                value.set(key, source.get(key));
            }
        }
        return value;
    }

    /** 一个模型节点内的一次请求，字段访问统一在轮级锁内完成。 */
    public final class Attempt {
        private final int sequence;
        private final ArrayNode messages = JSON.createArrayNode();
        private final ObjectNode output = JSON.createObjectNode();
        private final ObjectNode delta = JSON.createObjectNode();
        private final StringBuilder text = new StringBuilder();
        private final Map<Integer, ToolParts> tools = new TreeMap<>();
        private int used;
        private String problem;

        private Attempt(int sequence) {
            this.sequence = sequence;
        }

        /** 同步或流式 OpenAI 兼容响应。解析失败仅标注诊断缺失。 */
        public void accept(String payload) {
            synchronized (ModelMessages.this) {
                if (!closed) {
                    read(payload, false);
                }
            }
        }

        private void read(String payload, boolean request) {
            if (problem != null || payload == null) {
                return;
            }
            if (payload.length() > CALL_LIMIT) {
                problem = LIMIT;
                return;
            }
            int size = payload.getBytes(StandardCharsets.UTF_8).length;
            if (used + size > CALL_LIMIT || bytes + size > TURN_LIMIT) {
                problem = LIMIT;
                return;
            }
            used += size;
            bytes += size;
            try {
                String data = payload.startsWith("data:") ? payload.substring(5).strip() : payload;
                if (data.isBlank() || DONE.equals(data)) {
                    return;
                }
                JsonNode root = JSON.readTree(data);
                if (request) {
                    if (!root.path(MESSAGES).isArray()) {
                        problem = INVALID;
                    } else {
                        root.path(MESSAGES).forEach(item -> messages.add(message(item)));
                    }
                } else {
                    merge(root.path("choices").path(0));
                }
            } catch (Exception malformed) {
                problem = INVALID;
            }
        }

        /** usage 空帧没有 choice，结束原因有时与最后一段正文分开发送。 */
        private void merge(JsonNode choice) {
            if (choice.hasNonNull(FINISH)) {
                output.set(FINISH, choice.get(FINISH));
            }
            if (choice.hasNonNull(MESSAGE)) {
                output.set("message", message(choice.get("message")));
                return;
            }
            JsonNode chunk = choice.path("delta");
            if (chunk.hasNonNull(ROLE)) {
                delta.set(ROLE, chunk.get(ROLE));
            }
            if (chunk.hasNonNull(CONTENT)) {
                text.append(chunk.path(CONTENT).asText());
                delta.putNull(CONTENT);
            }
            for (JsonNode tool : chunk.path(CALLS)) {
                tools.computeIfAbsent(tool.path("index").asInt(), ignored -> new ToolParts()).append(tool);
            }
        }

        private ObjectNode result() {
            ObjectNode value = JSON.createObjectNode();
            if (problem != null) {
                return value.put("problem", problem);
            }
            value.set(MESSAGES, messages);
            if (delta.has(CONTENT)) {
                delta.put(CONTENT, text.toString());
            }
            if (!tools.isEmpty()) {
                ArrayNode calls = delta.putArray(CALLS);
                tools.values().forEach(parts -> calls.add(parts.result()));
            }
            if (!delta.isEmpty()) {
                output.set("message", delta);
            }
            value.set("output", output);
            return value;
        }
    }

    /** 并行工具按 index 分组，arguments 必须保留为原始字符串。 */
    private static final class ToolParts {
        private final ObjectNode call = JSON.createObjectNode();
        private final StringBuilder name = new StringBuilder();
        private final StringBuilder args = new StringBuilder();

        private void append(JsonNode part) {
            for (String key : TOOL_FIELDS) {
                if (part.hasNonNull(key)) {
                    call.set(key, part.get(key));
                }
            }
            name.append(part.path(FUNCTION).path("name").asText(""));
            args.append(part.path(FUNCTION).path("arguments").asText(""));
        }

        private ObjectNode result() {
            call.putObject(FUNCTION).put("name", name.toString()).put("arguments", args.toString());
            return call;
        }
    }
}
