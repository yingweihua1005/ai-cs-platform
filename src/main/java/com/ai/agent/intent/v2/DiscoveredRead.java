package com.ai.agent.intent.v2;

import com.ai.config.McpClientRegistry;
import com.ai.tool.IdentityGuardedTool;
import com.fasterxml.jackson.databind.JsonNode;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static com.ai.agent.intent.v2.RouteDecision.Action;
import static com.ai.agent.intent.v2.RouteDecision.RejectedException;

/**
 * 主 Agent 从本次 MCP 注册结果取得的只读能力。默认采用原始参数契约，集合声明增加回执校验。
 * 启动后只读，不缓存调用身份、实参或查询结果。领域详情在发现前已单独绑定。
 * @author ai-cs-platform
 */
record DiscoveredRead(String domain, Action action, Map<String, Object> schema, DomainCatalog.Read receipt) {
    private static final String COLLECTION = "ai.cs/collection";
    private static final String PROPERTIES = "properties";
    private static final String TOTAL = "total";
    private static final String OBJECT_FIELD = "field";
    private static final Set<String> INJECTED = Set.of("callerToken", "traceId");
    private static final Set<String> RESERVED = Set.of("userId", "tenantId", "_intent", "callerToken", "traceId");
    /** 限制单个回执进入反序列化和模型上下文的规模，超限不能截断后冒充完整结果。 */
    private static final int MAX_CHARS = 65536;
    private static final JsonSchemaValidator VALIDATOR = JsonSchemaValidator.getDefault();

    /** @return 只有明确只读且没有相反破坏性声明的端点工具可供执行。 */
    static boolean readOnly(McpSchema.Tool definition) {
        var hints = definition.annotations();
        return hints != null && Boolean.TRUE.equals(hints.readOnlyHint())
                && !Boolean.TRUE.equals(hints.destructiveHint());
    }

    /** @return 同一次发现的所有非详情只读契约，禁止已停用或其他来源的详情走通用路径。 */
    static Map<String, DiscoveredRead> discover(Map<String, McpClientRegistry.Source> sources,
                                                DomainCatalog catalog, Set<String> assigned) {
        Map<String, DiscoveredRead> result = new LinkedHashMap<>();
        for (var source : sources.values()) {
            for (var pair : source.definitions().entrySet()) {
                String name = pair.getKey();
                var definition = pair.getValue();
                if (assigned.contains(name) || !readOnly(definition)) {
                    continue;
                }
                var tool = source.toolkit().getTool(name);
                var schema = businessSchema(tool.getParameters());
                var fields = ((Map<?, ?>) schema.get(PROPERTIES)).keySet();
                if (fields.stream().anyMatch(catalog.objectFields()::contains)) {
                    continue;
                }
                if (fields.stream().anyMatch(RESERVED::contains)) {
                    throw new IllegalStateException("只读工具占用平台字段 " + name);
                }
                var read = definition.meta() != null && definition.meta().containsKey(COLLECTION)
                        ? collection(source.client().getId(), catalog, schema, definition.meta().get(COLLECTION),
                        IdentityGuardedTool.needsGuard(tool))
                        : new DiscoveredRead(DomainCatalog.GENERAL, Action.READ, schema, null);
                if (read != null && result.putIfAbsent(name, read) != null) {
                    throw new IllegalStateException("只读能力重名 " + name);
                }
            }
        }
        return Map.copyOf(result);
    }

    /** @return 模型和本地校验共用业务参数副本，保留可选字段和原始约束。 */
    private static Map<String, Object> businessSchema(Map<String, Object> raw) {
        var schema = new LinkedHashMap<>(raw);
        Map<String, Object> fields = new LinkedHashMap<>();
        if (raw.get(PROPERTIES) instanceof Map<?, ?> props) {
            props.forEach((key, value) -> fields.put(key.toString(), value));
        }
        INJECTED.forEach(fields::remove);
        schema.put(PROPERTIES, Map.copyOf(fields));
        schema.put("required", raw.get("required") instanceof List<?> required
                ? required.stream().filter(key -> !INJECTED.contains(key)).toList() : List.of());
        schema.put("additionalProperties", false);
        return Map.copyOf(schema);
    }

    /** @return 集合按受信来源及对象字段归属。未发布该域时不放权，格式错误拒绝启动。 */
    private static DiscoveredRead collection(String client, DomainCatalog catalog, Map<String, Object> schema,
                                              Object metadata, boolean guarded) {
        if (!guarded || !Map.of().equals(schema.get(PROPERTIES)) || !(metadata instanceof Map<?, ?> tag)) {
            throw new IllegalStateException("集合读取要求认证身份且无业务入参");
        }
        boolean recognized = "LIST".equals(tag.get("action")) || "COUNT".equals(tag.get("action"));
        if (!recognized || !(tag.get(OBJECT_FIELD) instanceof String field) || field.isBlank()) {
            throw new IllegalStateException("集合读取元数据或认证契约无效");
        }
        for (var entry : catalog.entries().values()) {
            for (var read : entry.reads()) {
                if (client.equals(read.client()) && field.equals(read.field())) {
                    return new DiscoveredRead(entry.code(), Action.valueOf(tag.get("action").toString()), schema, read);
                }
            }
        }
        return null;
    }

    /** 校验模型提交的真实参数和声明。分句存在性由批次统一验证，集合不继承历史对象。 */
    void authorize(RouteDecision decision, Map<String, Object> args) {
        if (!domain.equals(decision.domain()) || action != decision.action() || !decision.binding().isEmpty()
                || !Set.of(RouteDecision.Relation.NEW, RouteDecision.Relation.SWITCH,
                RouteDecision.Relation.CORRECT).contains(decision.relation())
                || args.keySet().stream().anyMatch(RESERVED::contains)
                || !VALIDATOR.validate(schema, args).valid()) {
            throw new RejectedException("INVALID_READ");
        }
    }

    /** @return 核实后可交给模型的正文，空集合有效，回执错误不能转成零或空列表。 */
    String project(String body) throws com.fasterxml.jackson.core.JsonProcessingException {
        if (body.isBlank() || body.length() > MAX_CHARS) {
            throw new RejectedException("RECEIPT_SIZE");
        }
        if (action == Action.READ) {
            return body;
        }
        JsonNode data = RouteRun.JSON.readTree(body);
        if (action == Action.COUNT) {
            var count = data.path(TOTAL);
            if (!count.isIntegralNumber() || !count.canConvertToLong() || count.longValue() < 0 || data.size() != 1) {
                throw new RejectedException("RECEIPT_COUNT");
            }
            return data.toString();
        }
        if (!data.isArray()) {
            throw new RejectedException("RECEIPT_LIST");
        }
        var rows = RouteRun.JSON.createArrayNode();
        for (var item : data) {
            var id = item.path(receipt.receiptId());
            var status = item.path(receipt.receiptStatus());
            if (!id.isTextual() || id.textValue().isBlank() || status.asText("").isBlank()) {
                throw new RejectedException("RECEIPT_ITEM");
            }
            // 列表不把地址、联系人或其他未声明列放入主会话。
            rows.addObject().put(receipt.receiptId(), id.textValue()).put(receipt.receiptStatus(), status.asText());
        }
        return rows.toString();
    }
}
