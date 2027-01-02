package com.ai.agent.intent.v2;

import com.ai.config.McpClientRegistry;
import com.ai.tool.IdentityGuardedTool;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 启动时从真实 SDK 注册结果确定可校验的只读能力。不可变注册信息不含用户数据。
 * 同形参数的集合由端点元数据标注，普通只读工具按发现结果发布，不从名称或描述猜测领域。
 * @author ai-cs-platform
 */
public final class RouteTools {
    private static final String PROPERTIES = "properties";
    static final String CONTROL = "dialogue_control";
    static final String KNOWLEDGE = "search_knowledge";
    static final String INTENT = "_intent";
    private static final Map<String, Object> TEXT = Map.of("type", "string");
    private static final Map<String, Object> REFS = Map.of("type", "array", "items", TEXT);
    static final String TARGET = "target";
    static final String TASK = "task";
    private final Map<String, String> domains;
    private final Map<String, Map<String, DomainCatalog.Read>> permissions;
    private final Map<String, DiscoveredRead> discovered;
    private final boolean knowledgeEnabled;
    private final DomainCatalog catalog;

    /** 每个启用契约都须唯一匹配真实来源，不允许单项失败后部分发布。 */
    public RouteTools(Map<String, McpClientRegistry.Source> sources, DomainCatalog catalog, boolean knowledge) {
        this.catalog = catalog;
        Map<String, String> delegates = new LinkedHashMap<>();
        Map<String, Map<String, DomainCatalog.Read>> resolved = new LinkedHashMap<>();
        Set<String> names = new java.util.HashSet<>();
        for (var entry : catalog.entries().values()) {
            Map<String, DomainCatalog.Read> reads = new LinkedHashMap<>();
            for (var read : entry.reads()) {
                var source = sources.get(read.client());
                if (source == null || !read.client().equals(source.client().getId())) {
                    throw new IllegalStateException("V2 未注册可信 MCP 来源 " + entry.code());
                }
                var matches = source.toolkit().getToolNames().stream()
                        .filter(name -> DiscoveredRead.readOnly(source.definitions().get(name)))
                        .filter(name -> matches(source.toolkit().getTool(name), read.field())).toList();
                if (matches.size() != 1 || delegates.containsKey(matches.getFirst()) || !names.add(matches.getFirst())) {
                    throw new IllegalStateException("领域只读契约缺失或不唯一 " + entry.code());
                }
                reads.put(matches.getFirst(), read);
                delegates.put(matches.getFirst(), entry.code());
            }
            // 该键集合会拼入决策提示。保留配置顺序，避免不同 JVM 的不可变 Map 迭代顺序改变提示内容。
            resolved.put(entry.code(), java.util.Collections.unmodifiableMap(reads));
            if (delegates.putIfAbsent(entry.delegate(), entry.code()) != null || names.contains(entry.delegate())) {
                throw new IllegalStateException("委派名称冲突 " + entry.code());
            }
        }
        discovered = DiscoveredRead.discover(sources, catalog, delegates.keySet());
        discovered.forEach((name, read) -> delegates.put(name, read.domain()));
        domains = java.util.Collections.unmodifiableMap(delegates);
        permissions = Map.copyOf(resolved);
        knowledgeEnabled = knowledge;
    }

    /** @return 经来源、身份和只读契约确认的本域工具，不提供跨域默认权限。 */
    Map<String, DomainCatalog.Read> permissions(String domain) {
        return permissions.getOrDefault(domain, Map.of());
    }

    /** @return 主 Agent 独占的通用读取，委派只能取得详情集合。 */
    Map<String, DiscoveredRead> discovered() {
        return discovered;
    }

    /** @return 主 Agent 的委派参数，与直接工具调用的参数分开。 */
    static Map<String, Object> parameters() {
        return Map.of("type", "object", PROPERTIES, Map.of(TARGET, TEXT, TASK, TEXT),
                "required", List.of(TARGET, TASK), "additionalProperties", false);
    }

    /** 只收窄工具权限。业务配置不得改变身份校验、只读要求和实际入参集合。 */
    private static boolean matches(AgentTool tool, String field) {
        return tool.isReadOnly() && IdentityGuardedTool.needsGuard(tool)
                && tool.getParameters().get(PROPERTIES) instanceof Map<?, ?> props
                && props.keySet().equals(Set.of(field, "callerToken", "traceId"))
                && props.get(field) instanceof Map<?, ?> type && "string".equals(type.get("type"));
    }

    /** @return 已经与实际工具核对过的目录。 */
    DomainCatalog catalog() {
        return catalog;
    }

    /** @return 供主 Agent 选择动作的能力说明，不把领域子 Agent 内部提示词或身份参数放入目录。 */
    public String instructions() {
        StringBuilder text = new StringBuilder("\n可用领域（代码、职责、直接工具、委派入口）如下。仅可选本轮实际可见工具。\n");
        catalog.entries().forEach((domain, entry) -> {
            text.append(domain).append(" ").append(entry.role().label()).append(" ")
                    .append(entry.description()).append(" 直接查询=").append(permissions(domain).keySet())
                    .append(" 分析委派=").append(entry.delegate()).append("\n");
        });
        return text.toString();
    }

    /** @return 真实发现的授权领域，普通只读工具归通用域，未知工具没有权限。 */
    String domain(String name) {
        return domains.get(name);
    }

    /** @return 平台本地检索由开关和注册同时限定。 */
    boolean knowledge(String name) {
        return knowledgeEnabled && KNOWLEDGE.equals(name);
    }

    /** @return 普通读取无需编号，详情必须有候选对象，绝不修改共享注册表。 */
    List<ToolSchema> visible(List<ToolSchema> tools, boolean suspend, RouteRun run) {
        return tools.stream().filter(t -> CONTROL.equals(t.getName()) || knowledge(t.getName())
                        || (!suspend && discovered.containsKey(t.getName()))
                        || (!suspend && domains.containsKey(t.getName())
                        && (run.delegationEnabled() || permissions(domain(t.getName())).containsKey(t.getName()))
                        && !run.targets(domain(t.getName())).isEmpty()))
                .map(t -> extend(t, run)).toList();
    }

    /** @return 克隆最外层对象，子属性保留 SDK 原定义，绝不修改共享注册表。 */
    private ToolSchema extend(ToolSchema tool, RouteRun run) {
        var read = discovered.get(tool.getName());
        Map<String, Object> schema = new LinkedHashMap<>(read == null ? tool.getParameters() : read.schema());
        Map<String, Object> fields = new LinkedHashMap<>();
        if (schema.get(PROPERTIES) instanceof Map<?, ?> props) {
            props.forEach((key, value) -> fields.put(key.toString(), value));
        }
        fields.remove("traceId");
        String domain = domain(tool.getName());
        if (domain != null && read == null) {
            // 仅缩小模型可见的对象集合，实际 MCP 声明和注册表保持不变。
            var direct = permissions(domain).get(tool.getName());
            fields.put(direct == null ? TARGET : direct.field(), Map.of("type", "string", "enum", run.targets(domain)));
        }
        if (fields.putIfAbsent(INTENT, intentSchema(domain, run, knowledge(tool.getName()), read)) != null) {
            throw new IllegalStateException("工具定义占用 V2 保留字段");
        }
        schema.put("properties", fields);
        if (read == null) {
            schema.put("required", List.copyOf(fields.keySet()));
        } else {
            var required = (List<?>) schema.get("required");
            schema.put("required", java.util.stream.Stream.concat(required.stream(),
                    java.util.stream.Stream.of(INTENT)).toList());
        }
        schema.put("additionalProperties", false);
        // 直接在动作旁列出合法引用对，避免长提示中同域多对象的引用与分句错配。
        String description = tool.getDescription();
        if (domain != null && read == null) {
            description += " 本轮参数对应关系：" + run.detailReferences(domain);
        }
        return ToolSchema.builder().name(tool.getName()).description(description)
                .parameters(schema).outputSchema(tool.getOutputSchema()).strict(tool.getStrict()).build();
    }

    /** @return 紧凑语义字段，引用由本轮 Java 提供。保持本地校验独立于模型供应商。 */
    private Map<String, Object> intentSchema(String domain, RouteRun run, boolean knowledge, DiscoveredRead read) {
        if (read != null) {
            var fields = Map.of("domain", choice(domain), "action", choice(read.action().name()),
                    "relation", choice("NEW", "SWITCH", "CORRECT"),
                    "evidence", Map.of("type", "array", "minItems", 1,
                            "items", Map.of("type", "string", "pattern", "^" + RouteEvidence.CLAUSE + "$"),
                            "description", "必须填写本轮请求所在分句的编号数组。"),
                    "binding", choice(""), "exclude", REFS);
            return Map.of("type", "object", PROPERTIES, fields, "required", List.copyOf(fields.keySet()),
                    "additionalProperties", false);
        }
        List<String> refs = domain == null ? List.of() : run.bindings(domain);
        Map<String, Object> actions = domain == null
                ? choice("DETAIL", "EXPLAIN", "STOP", "REQUEST_CHANGE", "LIST") : choice("DETAIL");
        Map<String, Object> props = Map.of("domain", domain == null
                        ? Map.of("type", "string", "enum", catalog.choices()) : choice(domain),
                "action", knowledge ? choice("EXPLAIN") : actions,
                "relation", relations(domain, refs),
                "evidence", domain == null ? REFS : Map.of("type", "array", "minItems", 1,
                        "items", TEXT, "description", run.detailReferences(domain)),
                "binding", domain == null ? choice("")
                        : Map.of("type", "string", "enum", refs), "exclude", REFS);
        return Map.of("type", "object", "properties", props,
                "required", List.copyOf(props.keySet()), "additionalProperties", false);
    }

    /** 只有一种可用凭据时同步收紧协议字段。是否发起调用仍由主 Agent 决定。 */
    private static Map<String, Object> relations(String domain, List<String> refs) {
        if (domain == null) {
            return choice("NEW", "CORRECT", "SWITCH", "STOP");
        }
        if (refs.equals(List.of(RouteRun.PENDING))) {
            return choice("SUPPLY");
        }
        if (refs.equals(List.of(RouteRun.FOCUS))) {
            return choice("FOLLOW_UP");
        }
        return refs.contains(RouteRun.PENDING) ? choice("NEW", "SUPPLY", "CORRECT", "SWITCH")
                : choice("NEW", "CORRECT", "SWITCH");
    }

    /** @return 有限词表的字符串约束。 */
    private static Map<String, Object> choice(String... options) {
        return Map.of("type", "string", "enum", List.of(options));
    }

    /** 本地控制只提交本轮草案，SDK 成功直接返回后由轮次层审核与提交。 */
    public static final class Control implements AgentTool {
        @Override
        public String getName() {
            return CONTROL;
        }

        @Override
        public String getDescription() {
            return "ASK 追问缺少的详情编号（action=DETAIL，binding 为空，question 填写给用户的简短追问，其他动作的 question 填空字符串），CONFIRM_TARGET 确认查询对象，STOP 仅停止对话，UNSUPPORTED 表达无法办理。";
        }

        @Override
        public boolean isReturnDirect() {
            return true;
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of("type", "object", "properties",
                    Map.of("control", choice("ASK", "CONFIRM_TARGET", "STOP", "UNSUPPORTED"),
                            "question", TEXT),
                    "required", List.of("control", "question"));
        }

        /** @return 仅允许通过整批校验的调用取得本轮控制回复。 */
        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.fromSupplier(() -> {
                RouteRun run = RouteRun.current(param.getRuntimeContext());
                return run == null ? ToolResultBlock.error("NO_ACTIVE_ROUTE")
                        : ToolResultBlock.text(run.control(param.getToolUseBlock().getId()));
            });
        }
    }
}
