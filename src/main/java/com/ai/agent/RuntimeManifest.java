package com.ai.agent;

import com.ai.common.EvaluationWire;
import com.ai.config.AiCsProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 每个已装配的 Agent 独占一份不可变描述。清单仅序列化受控元数据与摘要，正文单独登记，不缓存租户或会话状态。
 * @author ai-cs-platform
 */
public record RuntimeManifest(String channel, String id, Map<String, Component> components, String json) {
    private static final String ARCHIVE_SUFFIX = ".jar";
    private static final String REVISION = "[a-zA-Z0-9_.:/-]{1,128}";
    private static final String COMPONENT_KEY = "[a-zA-Z0-9_.:-]{1,255}";
    public static final String LEGACY = "runtime-v1";
    public static final String FORMAT = "runtime-v2";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 来源修订号和内容摘要分列，远端无修订信息时不臆造。 */
    public record Component(String key, String digest, String source, String revision, String type,
                            String format, @com.fasterxml.jackson.annotation.JsonIgnore String content) {
        /** 调试与异常链不得展开模板、配置和规则内容。 */
        @Override
        public String toString() {
            return key + "@" + digest;
        }
    }

    /** @return 校验数据库正文与清单引用使用同一指纹编码。 */
    public static String fingerprint(String key, String source, String format, String content) {
        return EvaluationWire.digest(encode(List.of(FORMAT, key, source, format, content)));
    }

    /** @return 静态模板保留实际换行，配置按稳定键规范化。先去敏再计算摘要。 */
    public static Component component(String key, String source, Object value, String revision) {
        int separator = key.indexOf('.');
        if (!key.matches(COMPONENT_KEY) || separator < 0) {
            throw new IllegalArgumentException("非法组件键");
        }
        String type = key.substring(0, separator).toUpperCase(java.util.Locale.ROOT);
        String format = value instanceof String ? "TEXT" : "JSON";
        String content = null;
        if (value instanceof String text) {
            content = text.matches("[a-f0-9]{40}|[a-f0-9]{64}") ? text : ComponentContent.clean(text);
        } else if (value != null) {
            content = encode(ComponentContent.sanitize(JSON.valueToTree(value)));
        }
        String digest = content == null ? null : fingerprint(key, source, format, content);
        String label = revision != null && revision.matches(REVISION)
                && (revision.matches("[a-f0-9]{40}|[a-f0-9]{64}") || revision.equals(ComponentContent.clean(revision))) ? revision : null;
        return new Component(key, digest, source, label, type, format, content);
    }

    /** @return 以固定顺序编码的 JSON，不保留对象字段插入顺序。 */
    public static String encode(Object value) {
        try {
            return JSON.writeValueAsString(normalize(JSON.valueToTree(value)));
        } catch (IOException failure) {
            throw new IllegalArgumentException("版本编码失败", failure);
        }
    }

    /** @return 对象字段排序，数组与模板字符原序保留。 */
    private static JsonNode normalize(JsonNode value) {
        if (value.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            value.fields().forEachRemaining(e -> sorted.put(e.getKey(), normalize(e.getValue())));
            return JSON.valueToTree(sorted);
        }
        if (value.isArray()) {
            var result = JSON.createArrayNode();
            value.forEach(item -> result.add(normalize(item)));
            return result;
        }
        if (value.isFloatingPointNumber()) {
            return com.fasterxml.jackson.databind.node.DecimalNode.valueOf(value.decimalValue().stripTrailingZeros());
        }
        return value;
    }

    /** @return 当前实际制品摘要。IDE 的 classes 目录没有可核验的运行包。 */
    public static String artifact() {
        var source = new org.springframework.boot.system.ApplicationHome(RuntimeManifest.class).getSource();
        if (source == null || !source.isFile() || !source.getName().endsWith(ARCHIVE_SUFFIX)) {
            return null;
        }
        try (var in = Files.newInputStream(source.toPath())) {
            var sha = MessageDigest.getInstance("SHA-256");
            new java.security.DigestInputStream(in, sha).transferTo(java.io.OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(sha.digest());
        } catch (IOException | java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("运行制品无法核验", failure);
        }
    }

    /**
     * 启动期间单线程使用，完成后只向运行时提供不可变结果。
     * @author ai-cs-platform
     */
    public static final class Builder {
        private final Map<String, Component> entries = new TreeMap<>();

        /** @param value 只接受对应装配点提取的静态白名单字段，不接收用户上下文。 */
        public void put(String key, String source, Object value) {
            add(key, source, value, null);
        }

        /** 可读修订号只接受构建标识或受控模型名，避免输出任意配置字符串。 */
        private void add(String key, String source, Object value, String revision) {
            if (entries.putIfAbsent(key, component(key, source, value, revision)) != null) {
                throw new IllegalArgumentException("组件键无效或重复");
            }
        }

        /** @return 仅由真实装配形成的快照，不读取 JVM 环境变量全集。 */
        public RuntimeManifest build(AiCsProperties config, boolean evaluation, String revision, String artifact) {
            String channel = evaluation ? "EVALUATION" : "ORDINARY";
            add("build.jar", "ARTIFACT", artifact, artifact);
            add("build.commit", "CI", revision, revision);
            var models = config.getModel();
            add("model.primary", "ENDPOINT", ComponentContent.model(models.getPrimary()),
                    models.getPrimary().getModelId());
            add("model.small", "ENDPOINT", ComponentContent.model(models.getSmall()),
                    models.getSmall().getModelId());
            put("routing.policy", "CONFIG", config.getAgent().getRouting());
            // 与领域最终拼装提示分开，以区分配置变更和公共约束变更。
            config.getAgent().getDomains().forEach((code, domain) -> {
                if (domain.isEnabled()) {
                    put("prompt.role." + code.toUpperCase(java.util.Locale.ROOT), "CONFIG", domain.getPrompt());
                }
            });
            put("rag.strategy", "CONFIG", ComponentContent.retrieval(config.getKnowledge()));
            put("memory.policy", "CONFIG", ComponentContent.memory(config.getMemory(), evaluation));
            put("memory.compaction", "CONFIG", config.getCompaction());
            put("context.policy", "CONFIG", ComponentContent.fields("context", config.getContext(),
                    "maxInputTokens", config.getToken().getMaxInputTokens()));
            put("guard.input", "RULES", ComponentContent.guard(config.getGuard(), true));
            put("guard.output", "RULES", ComponentContent.guard(config.getGuard(), false));
            String payload = encode(entries.values());
            String id = EvaluationWire.digest(encode(List.of(FORMAT, channel, entries)));
            return new RuntimeManifest(channel, id, Map.copyOf(entries), payload);
        }
    }
}
