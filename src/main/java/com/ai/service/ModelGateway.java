package com.ai.service;

import com.ai.config.AiCsProperties;
import com.ai.config.AiCsProperties.Endpoint;
import com.ai.dto.ModelCallResult;
import com.ai.dto.ModelMessage;
import com.ai.dto.ModelUsage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 模型网关（小模型旁路专用）：守卫语义复核 / 会话摘要 / 会话蒸馏等同步短旁路的调用入口。
 *
 * <p><b>职责边界（tasks 3.1 完成后收窄）</b>：对话主链路已由 AgentScope HarnessAgent 承担
 * （{@code HarnessAgentRuntime}，见 3.1 完成备注），旧的自建主链路 {@code streamPrimary}
 * 已删除——本类现在只服务<b>非流式短旁路</b>：单次 1.5s 超时、有限重试、失败如实抛错，
 * 由调用方按「只收紧不放松 / 跳过摘要」的保守策略处理（守卫 fail-closed 拦截）。
 *
 * <p><b>核心红线（CONSTITUTION §2 / model-gateway spec）</b>：
 * 本类只发真实 HTTP 请求，绝不返回固定话术、空结果或本地模拟来冒充模型答复。
 *
 * <p><b>重试判定（tasks 3.2）</b>：仅 5xx、429 与网络异常可重试；
 * 其余 4xx（参数、鉴权错误）立即失败不重试——重试一个参数错误只会放大错误。
 * 该语义与 SDK 主链路的 {@code ExecutionConfig.RETRYABLE_ERRORS} 谓词保持一致。
 *
 * <p>本类不参与意图判断或主模型替答。
 *
 * <p><b>实现选择</b>：JDK21 原生 {@link HttpClient}，无 reactor 复杂度，旁路是简单
 * 请求-响应模型，重试状态机完全在本类可控。
 *
 * <p><b>多实例</b>：本类无状态（HttpClient 线程安全，构造期建好复用），
 * 指标走 Micrometer 全局注册，不依赖任何进程内共享计数（CONSTITUTION §5）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelGateway {
    private static final String INJECTION_REVIEW = "注入风险复核";
    private static final String CONTENT_REVIEW = "内容安全复核";

    private final AiCsProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    /** 小模型 HTTP 客户端：旁路调用，通常直连。 */
    private HttpClient smallClient;

    /** 可重试失败计数（5xx + 网络错误），用于可观测基线。 */
    private Counter retryCounter;

    /**
     * 构造期建好客户端并登记指标。
     *
     * <p>客户端一旦建好即线程安全、可跨请求复用；不要每次调用都 {@code newHttpClient}，
     * 否则连接无法复用、FD 会在高并发下耗尽。
     */
    @PostConstruct
    public void init() {
        this.smallClient = buildClient(properties.getModel().getSmall());
        this.retryCounter = Counter.builder("aics.model.retry.total")
                .description("模型可重试失败触发的重试次数").register(meterRegistry);
    }

    /**
     * 按端点配置构建 HTTP 客户端：有代理主机时走 HTTP 代理，否则直连。
     *
     * <p>代理地址只记录主机与端口，不记录任何密钥（CONSTITUTION §3）。
     */
    private HttpClient buildClient(Endpoint endpoint) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(endpoint.getTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER);
        String proxyHost = endpoint.getProxyHost();
        if (proxyHost != null && !proxyHost.isBlank()) {
            InetSocketAddress proxyAddr = new InetSocketAddress(proxyHost, endpoint.getProxyPort());
            builder.proxy(ProxySelector.of(proxyAddr));
            log.info("模型客户端使用代理：model={} proxyHost={} proxyPort={}",
                    endpoint.getModelId(), proxyHost, endpoint.getProxyPort());
        }
        return builder.build();
    }

    /**
     * 非流式调用小模型：旁路（守卫语义复核 / 摘要 / 记忆蒸馏）用，返回完整文本（tasks 3.1/3.3）。
     *
     * <p>旁路失败由调用方按「只收紧不放松 / 跳过摘要」的保守策略处理，
     * 本方法只负责如实抛错，不吞异常、不返回假结果。
     *
     * @param messages 对话消息
     * @return 完整答复与计量
     * @throws ModelCallException 小模型调用失败（含超时、4xx、5xx 耗尽）
     */
    public ModelCallResult callSmall(List<ModelMessage> messages) throws ModelCallException {
        return callSmall(messages, "记忆处理");
    }

    /** 标注真实旁路职责和供应商实际上报的用量，不追加主模型账本。 */
    public ModelCallResult callSmall(List<ModelMessage> messages, String stage) throws ModelCallException {
        Endpoint small = properties.getModel().getSmall();
        // 旁路用短超时、有限重试；无 delta 回调（非流式）
        var span = com.ai.diagnostic.TurnTrace.current().child("SMALL_MODEL", stage)
                .attr("stage", stage).attr("model", small.getModelId());
        try {
            ModelCallResult result;
            try (var scope = span.enter()) {
                result = callWithRetry(smallClient, small, messages, delta -> { }, false, stage);
            }
            var usage = result.getUsage();
            if (usage != null) {
                span.attr("input", usage.getPromptTokens()).attr("output", usage.getCompletionTokens())
                        .attr("total", usage.getTotalTokens());
            }
            span.finish("OK", "已返回旁路结果");
            return result;
        } catch (ModelCallException failure) {
            span.finish("FAILED", failure.status == null ? "旁路模型请求失败" : "旁路模型 HTTP " + failure.status);
            throw failure;
        }
    }

    /**
     * 带重试的调用核心：构造 OpenAI 兼容请求，发 HTTP，按状态判定重试/失败，
     * 逐行解析 SSE，返回收敛结果。
     *
     * <p>{@code stream=true} 时响应体是 SSE 行流：每行形如 {@code data: {...}}，
     * 结束行是 {@code data: [DONE]}；usage 在最后一个分片里。
     * {@code stream=false} 时响应体是单个 JSON 对象。
     */
    private ModelCallResult callWithRetry(HttpClient client, Endpoint endpoint,
                                          List<ModelMessage> messages,
                                          Consumer<String> deltaSink,
                                          boolean stream, String stage) throws ModelCallException {
        var version = versionCall(stage);
        String body = buildRequestBody(endpoint, messages, stream);
        int maxAttempts = endpoint.getMaxRetries() + 1;
        ModelCallException lastFailure = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint.getBaseUrl().replaceAll("/$", "") + "/chat/completions"))
                        .timeout(Duration.ofMillis(endpoint.getTimeoutMs()))
                        .header("Content-Type", "application/json")
                        // 密钥只进请求头，绝不进日志/异常消息
                        .header("Authorization", "Bearer " + endpoint.getApiKey())
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
                com.ai.diagnostic.TurnTrace.current().attr("attempts", attempt);
                var capture = com.ai.diagnostic.TurnTrace.current().modelRequest(body);
                com.ai.diagnostic.TurnTrace.current().authorize(properties.getEvaluation().reserved(com.ai.common.TenantContext.currentTenantId()));
                var usage = com.ai.diagnostic.TurnTrace.current().evaluationCall("GUARD",
                        com.ai.diagnostic.EvaluationUsage.modelDigest(endpoint));
                return sendOnce(client, request, version, stream, deltaSink, capture, usage);
            } catch (ModelCallException failure) {
                // 仅对明确可重试的 HTTP 响应重发，解析失败不能重复出站。
                if (failure.status == null || !failure.isRetryable() || attempt >= maxAttempts) {
                    throw failure;
                }
                lastFailure = failure;
                retryCounter.increment();
            } catch (IOException e) {
                lastFailure = new ModelCallException("网络异常 model=" + endpoint.getModelId() + " : " + e.getClass().getSimpleName(), true);
                if (attempt < maxAttempts) {
                    retryCounter.increment();
                    continue;
                }
                throw lastFailure;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ModelCallException("模型调用被中断", true);
            }
        }
        throw lastFailure != null ? lastFailure : new ModelCallException("模型调用失败", true);
    }

    /** @return 单次出站的实际结果。异常退出时自动封闭本次尝试，重试策略由上层决定。 */
    private ModelCallResult sendOnce(HttpClient client, HttpRequest request, com.ai.agent.VersionRecorder.Call version,
                                     boolean stream, Consumer<String> deltaSink,
                                     com.ai.diagnostic.ModelMessages.Attempt capture,
                                     com.ai.diagnostic.EvaluationUsage.Call usage)
            throws IOException, InterruptedException, ModelCallException {
        try (var current = version.start()) {
            HttpResponse<Stream<String>> response = client.send(request, HttpResponse.BodyHandlers.ofLines());
            int status = response.statusCode();
            if (status >= java.net.HttpURLConnection.HTTP_BAD_REQUEST) {
                // 错误报文不进入业务异常。重试或退出前释放流，避免连接耗尽。
                response.body().close();
                throw new ModelCallException(status, isRetryable(status));
            }
            var result = parseResponse(response.body(), stream, deltaSink, capture);
            if (usage != null && result.getUsage() != null) {
                usage.record(result.getUsage().getPromptTokens(), result.getUsage().getCompletionTokens(),
                        result.getUsage().getCachedTokens());
            }
            current.finish("RETURNED");
            return result;
        }
    }

    /** @return 按服务端复核阶段选择真实模板，重试复用该次逻辑调用。 */
    private com.ai.agent.VersionRecorder.Call versionCall(String stage) {
        var span = com.ai.diagnostic.TurnTrace.current();
        if (INJECTION_REVIEW.equals(stage)) {
            return span.versionCall("REVIEW", "model.small", "prompt.review");
        }
        if (CONTENT_REVIEW.equals(stage)) {
            return span.versionCall("CONTENT", "model.small", "prompt.content");
        }
        return span.versionCall("SMALL", "model.small");
    }

    /** 构造 OpenAI 兼容请求体。两个真实模型都兼容 max_completion_tokens 参数。 */
    private String buildRequestBody(Endpoint endpoint, List<ModelMessage> messages, boolean stream) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode root = objectMapper.createObjectNode();
            root.put("model", endpoint.getModelId());
            root.put("stream", stream);
            root.put("max_completion_tokens", endpoint.getMaxCompletionTokens());
            com.fasterxml.jackson.databind.node.ArrayNode arr = root.putArray("messages");
            for (ModelMessage m : messages) {
                com.fasterxml.jackson.databind.node.ObjectNode node = arr.addObject();
                node.put("role", m.getRole());
                node.put("content", m.getContent() == null ? "" : m.getContent());
            }
            return objectMapper.writeValueAsString(root);
        } catch (IOException e) {
            throw new IllegalStateException("构造模型请求体失败", e);
        }
    }

    /** 逐行解析 SSE 或非流式 JSON，拼接文本、提取 usage / finishReason。 */
    private ModelCallResult parseResponse(Stream<String> lines, boolean stream, Consumer<String> deltaSink,
                                          com.ai.diagnostic.ModelMessages.Attempt capture)
            throws ModelCallException {
        StringBuilder text = new StringBuilder();
        ModelUsage usage = null;
        String finishReason = null;
        try (Stream<String> s = lines) {
            for (String line : (Iterable<String>) s::iterator) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String payload = trimmed;
                if (stream) {
                    if (!trimmed.startsWith("data:")) {
                        continue;
                    }
                    payload = trimmed.substring(5).trim();
                    if ("[DONE]".equals(payload)) {
                        break;
                    }
                }
                try {
                    JsonNode root = objectMapper.readTree(payload);
                    if (capture != null) {
                        capture.accept(payload);
                    }
                    JsonNode error = root.get("error");
                    if (error != null && !error.isNull()) {
                        throw new ModelCallException("模型返回错误事件", false);
                    }
                    JsonNode choices = root.get("choices");
                    if (choices != null && choices.isArray() && choices.size() > 0) {
                        JsonNode first = choices.get(0);
                        JsonNode deltaNode = first.get(stream ? "delta" : "message");
                        if (deltaNode != null) {
                            JsonNode content = deltaNode.get("content");
                            if (content != null && !content.isNull() && !content.asText().isEmpty()) {
                                String piece = content.asText();
                                text.append(piece);
                                // 逐片推送
                                deltaSink.accept(piece);
                            }
                        }
                        JsonNode fr = first.get("finish_reason");
                        if (fr != null && !fr.isNull()) {
                            finishReason = fr.asText();
                        }
                    }
                    JsonNode usageNode = root.get("usage");
                    if (usageNode != null && !usageNode.isNull()) {
                        usage = new ModelUsage();
                        usage.setPromptTokens(longOrNull(usageNode.get("prompt_tokens")));
                        usage.setCompletionTokens(longOrNull(usageNode.get("completion_tokens")));
                        usage.setTotalTokens(longOrNull(usageNode.get("total_tokens")));
                    }
                } catch (IOException e) {
                    throw new ModelCallException("解析模型响应失败：" + e.getClass().getSimpleName(), false);
                }
            }
        }
        return new ModelCallResult(text.toString(), usage, finishReason);
    }

    /** 安全读取可能为 null / 非数值的 token 字段。 */
    private Long longOrNull(JsonNode node) {
        return node != null && !node.isNull() && node.isNumber() ? node.asLong() : null;
    }

    /** 仅 5xx 与 429 视为可重试；4xx 其余一律不重试（tasks 3.2 参数错误不重试场景）。 */
    /** 判定 HTTP 状态是否可重试：5xx 与 429（限流）可重试，其余 4xx 属永久失败不再试。 */
    private boolean isRetryable(int status) {
        return status >= 500 || status == 429;
    }

    /** 模型调用失败：携带是否可重试标记，供重试状态机判定（不暴露密钥）。 */
    public static class ModelCallException extends Exception {
        private final boolean retryable;
        private final Integer status;

        /** 只传递受控 HTTP 状态码，不从异常正文解析或拼接消息。 */
        private ModelCallException(int status, boolean retryable) {
            super("HTTP " + status);
            this.status = status;
            this.retryable = retryable;
        }

        /** 构造模型调用异常；retryable 决定重试状态机是否继续尝试。 */
        public ModelCallException(String message, boolean retryable) {
            super(message);
            this.status = null;
            this.retryable = retryable;
        }

        /** 供重试状态机读取：true=可重试（5xx/429），false=永久失败（如鉴权错误）。 */
        public boolean isRetryable() {
            return retryable;
        }
    }
}
