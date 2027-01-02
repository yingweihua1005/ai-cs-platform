package com.ai.agent;

import com.ai.common.EvaluationWire;
import com.ai.common.PiiPatterns;
import com.ai.config.AiCsProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.net.URI;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 静态组件内容的写入边界。只从装配点取受控字段，任意外部工具定义还需递归检查。
 * 不接收请求体、模型输出、用户上下文或整个应用配置对象。
 * @author ai-cs-platform
 */
public final class ComponentContent {
    private static final int PAIR = 2;
    private static final String HEX_DIGEST = "[a-f0-9]{64}";
    private static final String MASK = "[已脱敏]";
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)^(?:api[_-]?key|client[_-]?(?:secret|key)|authorization|cookie|password|secret|"
            + "private[_-]?key|(?:access|refresh|caller)?[_-]?token|callerSecret|signature)$");
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)\\b(?:sk-|kbsec-)[\\w.-]+|\\bbearer\\s+[^\\s,]+|https?://[^\\s\"<>]+|"
            + "\\b(?:api[_-]?key|authorization|password|secret|(?:client|caller)[_-]?secret|"
            + "(?:access|refresh|caller)?[_-]?token)\\s*[:=]\\s*(?:(?:bearer|basic)\\s+)?[^\\s,;]+|"
            + "(?<![\\w.+-])[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}");

    private ComponentContent() { }

    /** @return 白名单字段的有序表示，保留显式 null 和原有类型。 */
    public static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> map = new TreeMap<>();
        for (int i = 0; i < pairs.length; i += PAIR) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    /** @return 不保留主机地址、用户、密码、查询串或片段，仅保留端点可比依据。 */
    public static String endpoint(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        try {
            URI url = URI.create(address);
            return EvaluationWire.digest(url.getScheme() + "://" + url.getHost() + ":"
                    + url.getPort() + url.getPath());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** @return 模型配置白名单。地址单独指纹化，密钥不参与版本计算。 */
    static Map<String, Object> model(AiCsProperties.Endpoint model) {
        return fields("endpointDigest", endpoint(model.getBaseUrl()), "modelId", model.getModelId(),
                "maxCompletionTokens", model.getMaxCompletionTokens(), "reasoningEffort", model.getReasoningEffort(),
                "maxRetries", model.getMaxRetries(), "timeoutMs", model.getTimeoutMs());
    }

    /** @return 知识服务配置。客户端授权字段不属于检索策略。 */
    static Map<String, Object> retrieval(AiCsProperties.Knowledge cfg) {
        return fields("enabled", cfg.getEnabled(), "kb", cfg.getKb(), "topK", cfg.getTopK(),
                "endpointDigest", endpoint(cfg.getBaseUrl()), "budget", cfg.getBudget(),
                "maxAttempts", cfg.getMaxAttempts(), "timeoutMs", cfg.getTimeoutMs(),
                "maxPerMinute", cfg.getMaxPerMinute(), "maxConcurrent", cfg.getMaxConcurrent());
    }

    /** @return 评测通道仅有会话记忆，不混入普通用户召回配置。 */
    static Map<String, Object> memory(AiCsProperties.Memory cfg, boolean evaluation) {
        if (evaluation) {
            return fields("scope", "SESSION", "enabled", false);
        }
        return fields("scope", "USER", "enabled", cfg.getEnabled(), "topK", cfg.getTopK(),
                "minScore", cfg.getMinScore(), "summaryInjectionEnabled", cfg.getSummaryInjectionEnabled(),
                "summaryInjectionLimit", cfg.getSummaryInjectionLimit(), "esIndex", cfg.getEsIndex(),
                "summaryInjectionDedupTtlSeconds", cfg.getSummaryInjectionDedupTtlSeconds(),
                "embeddingModel", cfg.getEmbeddingModel(), "embeddingDims", cfg.getEmbeddingDims(),
                "embeddingLocal", cfg.isEmbeddingLocal(), "embeddingTimeoutMs", cfg.getEmbeddingTimeoutMs(),
                "embeddingEndpointDigest", endpoint(cfg.getEmbeddingBaseUrl()),
                "esEndpointDigest", endpoint(cfg.getEsBaseUrl()), "sessionMemoryTtlMs", cfg.getSessionMemoryTtlMs());
    }

    /** @return 规则顺序与正则原样保留，外部审核只记录使用策略。 */
    static Map<String, Object> guard(AiCsProperties.Guard cfg, boolean input) {
        var result = fields("enabled", cfg.getEnabled(), "blockText", cfg.getBlockText(),
                "rules", input ? cfg.getRules() : cfg.getOutputRules());
        if (input) {
            result.put("maxInputChars", cfg.getMaxInputChars());
            result.put("judgeTailChars", cfg.getJudgeTailChars());
            result.put("reviewContextTurns", cfg.getReviewContextTurns());
        } else if (cfg.getExternalModeration() != null) {
            var ext = cfg.getExternalModeration();
            result.put("externalModeration", fields("enabled", ext.getEnabled(), "provider", ext.getProvider(),
                    "endpointDigest", endpoint(ext.getEndpoint())));
        }
        return result;
    }

    /** @return 静态模板和工具文本也可能包含个人信息或嵌入的凭证。 */
    static String clean(String text) {
        return PRIVATE.matcher(PiiPatterns.mask(text)).replaceAll(MASK);
    }

    /** @return 清理树的副本，保留数组顺序和类型，不改变 SDK 对象。 */
    static JsonNode sanitize(JsonNode node) {
        if (node.isTextual() && node.textValue().matches(HEX_DIGEST)) {
            // 端点指纹中的数字串不参与手机号掩码，否则可能损坏指纹。
            return node;
        }
        if (node.isTextual()) {
            return TextNode.valueOf(clean(node.textValue()));
        }
        if (node.isArray()) {
            var array = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> array.add(sanitize(item)));
            return array;
        }
        if (!node.isObject()) {
            return node;
        }
        ObjectNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        node.properties().forEach(entry -> {
            String key = entry.getKey();
            if (CREDENTIAL.matcher(key).matches() || !key.equals(clean(key))) {
                return;
            }
            result.set(key, sanitize(entry.getValue()));
        });
        return result;
    }
}
