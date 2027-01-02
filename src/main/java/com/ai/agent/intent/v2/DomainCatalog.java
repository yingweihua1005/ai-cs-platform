package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import com.ai.config.AiCsProperties.Agent.Domain;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.stereotype.Component;

/**
 * 领域授权目录。启动时复制并编译受信配置，运行期不保存会话数据。
 * 每个领域批准一组同对象的只读详情契约，工具名称由 RouteTools 从真实注册结果解析。
 * @author ai-cs-platform
 */
@Component
public final class DomainCatalog {
    static final String GENERAL = "GENERAL";
    private static final Set<String> RESERVED = Set.of("callerToken", "traceId", "userId", "_intent", "control");
    private static final String BINDING_SEPARATOR = ":";
    private static final int MAX_DOMAINS = 32;
    private static final int MAX_PATTERN = 512;
    private static final int MAX_FIELD_LENGTH = 64;
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private final Map<String, Entry> entries;
    private final Set<String> objectFields;

    /** @return 包含已停用域的对象字段，防止详情因域停用降级成普通读取。 */
    Set<String> objectFields() {
        return objectFields;
    }

    /** 授权字段与展示信息一并冻结，防止多个执行阶段读到不同配置。 */
    record Entry(String code, DomainAgentRegistry.Role role, String description, String client,
                 String field, Pattern idPattern,
                 List<Read> reads, String contract) {
        /** @return 稳定的本地委派名称，与远端 MCP 名称无关。 */
        String delegate() {
            return "delegate_" + code.toLowerCase(Locale.ROOT);
        }
    }

    /** 单个读取权限以来源和业务字段唯一定位。 */
    record Read(String client, String field, String receiptId, String receiptStatus) {
    }

    /** 领域宽度按最多六项的 turn.intent 列限定，领域子 Agent 名按 routed_agent 列限定。 */
    public DomainCatalog(AiCsProperties properties) {
        Map<String, Entry> enabled = new LinkedHashMap<>();
        Set<String> names = new HashSet<>(Set.of("main", "orchestrator", "ai-cs-agent"));
        Set<String> bindings = new HashSet<>();
        Set<String> fields = new HashSet<>();
        for (var pair : properties.getAgent().getDomains().entrySet()) {
            Domain spec = pair.getValue();
            if (spec.getField() != null) {
                fields.add(spec.getField());
            }
            spec.getAdditionalReads().stream().map(AiCsProperties.Agent.ReadContract::getField)
                    .filter(java.util.Objects::nonNull).forEach(fields::add);
            if (!spec.isEnabled()) {
                continue;
            }
            String code = pair.getKey().toUpperCase(Locale.ROOT);
            if (!code.matches("[A-Z][A-Z0-9_]{0,19}") || code.matches("[EC][0-9]+|F1|P1|GENERAL")
                    || enabled.containsKey(code)) {
                throw new IllegalStateException("领域代码非法、冲突或占用协议保留值");
            }
            String name = required(spec.getAgentId(), 32);
            if (!name.matches("[a-z][a-z0-9_-]*") || !names.add(name)) {
                throw new IllegalStateException("领域子 Agent 名称非法或重复");
            }
            String client = required(spec.getClient(), 61);
            String field = field(spec.getField());
            List<Read> reads = new java.util.ArrayList<>();
            reads.add(read(bindings, client, field, spec.getReceiptId(), spec.getReceiptStatus()));
            for (var other : spec.getAdditionalReads()) {
                reads.add(read(bindings, other.getClient(), other.getField(),
                        other.getReceiptId(), other.getReceiptStatus()));
            }
            var role = new DomainAgentRegistry.Role(name, required(spec.getLabel(), 32),
                    required(spec.getPrompt(), 4096));
            enabled.put(code, new Entry(code, role, required(spec.getDescription(), 512), client, field,
                    rule(spec.getIdPattern()), List.copyOf(reads),
                    fingerprint(code, name, spec.getIdPattern(), reads.toString())));
        }
        if (enabled.isEmpty() || enabled.size() > MAX_DOMAINS) {
            throw new IllegalStateException("启用领域数量须为 1 到 32");
        }
        entries = Collections.unmodifiableMap(enabled);
        objectFields = Set.copyOf(fields);
    }

    /** 同一读取契约不能重复发布或跨域共享，一个对象必须有可独立核验的状态字段。 */
    private static Read read(Set<String> bindings, String client, String key, String id, String status) {
        Read read = new Read(required(client, 61), field(key), field(id), field(status));
        if (id.equals(status) || !bindings.add(client + BINDING_SEPARATOR + key)) {
            throw new IllegalStateException("领域契约冲突，无法唯一绑定工具或核验回执");
        }
        return read;
    }

    /** 配置错误仅输出类型，避免将提示词或其他原始内容放入日志。 */
    private static String required(String value, int limit) {
        if (value == null || value.isBlank() || value.length() > limit || !value.equals(value.strip())
                || value.indexOf('\0') >= 0) {
            throw new IllegalStateException("领域配置必填值缺失、格式非法或超长");
        }
        return value;
    }

    /** 只允许顶层业务字段，禁止读取平台身份、控制和跟踪字段。 */
    private static String field(String name) {
        if (!FIELD_NAME.matcher(required(name, MAX_FIELD_LENGTH)).matches() || RESERVED.contains(name)) {
            throw new IllegalStateException("非法领域字段");
        }
        return name;
    }

    /** 只在启动期编译，禁止空匹配。 */
    private static Pattern rule(String value) {
        try {
            Pattern compiled = Pattern.compile(required(value, MAX_PATTERN));
            if (compiled.matcher("").find()) {
                throw new IllegalStateException("领域规则不得匹配空串");
            }
            return compiled;
        } catch (PatternSyntaxException invalid) {
            throw new IllegalStateException("领域正则非法");
        }
    }

    /** 跨实例仅继承同一契约。标识不含用户数据，也不作为授权凭证。 */
    private static String fingerprint(String... parts) {
        try {
            byte[] bytes = String.join("\0", parts).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("无法计算领域契约版本", unavailable);
        }
    }

    /** @return 只读的启用项，注册、模型协议和校验共用此集合。 */
    Map<String, Entry> entries() {
        return entries;
    }

    /** @return 缺失或停用领域一律拒绝。 */
    Entry require(String code) {
        Entry entry = entries.get(code);
        if (entry == null) {
            throw new RouteDecision.RejectedException("UNKNOWN_DOMAIN");
        }
        return entry;
    }

    /** 真实装配完成后分开登记提示和委派权限，避免将读取契约误认为提示版本。 */
    public void describe(com.ai.agent.RuntimeManifest.Builder builder) {
        entries.forEach((code, entry) -> {
            builder.put("prompt.domain." + code, "ROLE", entry.role().prompt());
            builder.put("routing.domain." + code, "CONTRACT", com.ai.agent.ComponentContent.fields(
                    "code", code, "agentId", entry.role().name(), "label", entry.role().label(),
                    "description", entry.description(), "idPattern", entry.idPattern().pattern(),
                    "reads", entry.reads(), "delegate", entry.delegate()));
        });
        builder.put("prompt.domain.constraint", "JAVA", DomainAgentRegistry.CONSTRAINT);
    }

    /** @return 持久化时使用的领域契约版本。 */
    public String contract(String domain) {
        return require(domain).contract();
    }

    /** @return 启用的业务领域和仅用于本地控制的通用值。 */
    List<String> choices() {
        return java.util.stream.Stream.concat(entries.keySet().stream(), java.util.stream.Stream.of(GENERAL)).toList();
    }
}
