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
 * 模型网关：对两个真实模型提供统一的 OpenAI 兼容调用入口（tasks 3.1~3.5）。
 *
 * <p><b>核心红线（CONSTITUTION §2 / model-gateway spec）</b>：
 * 本类只发真实 HTTP 请求，绝不返回固定话术、空结果或本地模拟来冒充模型答复。
 * 唯一允许返回非模型文本的场景是「所有真实路径都失败」后的兜底话术，
 * 且该话术来自配置，并把轮次落为失败终态——不是把降级当成成功。
 *
 * <p><b>实现选择</b>：用 JDK21 原生 {@link HttpClient} 而非 WebClient。原因：
 * <ol>
 *   <li>按端点配置代理（主模型走本地代理、小模型直连）用 {@code ProxySelector} 最直观；</li>
 *   <li>SSE 流式逐行用 {@code BodyHandlers.ofLines()} 是标准流式 API，背压与超时语义清晰；</li>
 *   <li>不引入 reactor 调试复杂度，重试/降级的状态机完全在本类可控。</li>
 * </ol>
 *
 * <p><b>重试判定（tasks 3.2）</b>：仅 5xx 与网络异常（连接失败/超时/IO）可重试；
 * 4xx（参数、鉴权、限流）立即失败不重试——重试一个参数错误只会放大错误。
 *
 * <p><b>降级（tasks 3.2）</b>：主模型耗尽后若 {@code degrade-to-small=true}，
 * 用小模型非流式补一次；仍失败才返回配置的兜底话术，由调用方落失败终态。
 *
 * <p><b>多实例</b>：本类无状态（HttpClient 线程安全，客户端在构造期建好复用），
 * 指标走 Micrometer 全局注册，不依赖任何进程内共享计数（CONSTITUTION §5）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelGateway {

    private final AiCsProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    /** 主模型 HTTP 客户端：按配置决定是否走代理。 */
    private HttpClient primaryClient;

    /** 小模型 HTTP 客户端：旁路调用，通常直连。 */
    private HttpClient smallClient;

    /** 可重试失败计数（5xx + 网络错误），用于可观测基线。 */
    private Counter retryCounter;

    /** 全部耗尽计数（触发兜底话术）。 */
    private Counter exhaustionCounter;

    /**
     * 构造期建好两个客户端并登记指标。
     *
     * <p>客户端一旦建好即线程安全、可跨请求复用；不要每次调用都 {@code newHttpClient}，
     * 否则连接无法复用、FD 会在高并发下耗尽。
     */
    @PostConstruct
    public void init() {
        this.primaryClient = buildClient(properties.getModel().getPrimary());
        this.smallClient = buildClient(properties.getModel().getSmall());
        this.retryCounter = Counter.builder("aics.model.retry.total")
                .description("模型可重试失败触发的重试次数").register(meterRegistry);
        this.exhaustionCounter = Counter.builder("aics.model.exhausted.total")
                .description("模型全部路径耗尽、触发兜底话术的次数").register(meterRegistry);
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
     * 流式调用主模型：逐片把文本增量推给 deltaSink，返回收敛后的完整结果（tasks 3.1）。
     *
     * <p>这是对话主链路的入口。网络重试在「收到首个 SSE 行之前」生效；一旦开始产出增量，
     * 就不重试（否则用户会看到两段重复文本），改为把已产出文本作为部分结果返回并落终态。
     *
     * @param messages 对话消息（system + 历史 + 当前输入）
     * @param deltaSink 流式增量回调，由轮次层负责推 SSE / 渠道；不得为 null
     * @return 完整答复与计量；主模型全失败时降级小模型，再失败返回兜底话术并标记失败
     */
    public ModelCallResult streamPrimary(List<ModelMessage> messages, Consumer<String> deltaSink) {
        Endpoint primary = properties.getModel().getPrimary();
        try {
            return callWithRetry(primaryClient, primary, messages, deltaSink, true);
        } catch (ModelCallException e) {
            return onPrimaryExhausted(messages, deltaSink, e);
        }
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
        Endpoint small = properties.getModel().getSmall();
        // 旁路用短超时、有限重试；无 delta 回调（非流式）
        return callWithRetry(smallClient, small, messages, delta -> { }, false);
    }

    /**
     * 主路径全部耗尽后的收口：先降级小模型（若开启），仍失败则返回配置兜底话术。
     *
     * <p>注意：兜底话术本身不是模型产出，调用方必须据 {@code finishReason=FALLBACK}
     * 把轮次落为失败终态，不能记成成功——这正是 spec「全部耗尽仍落明确失败终态」的要求。
     */
    private ModelCallResult onPrimaryExhausted(List<ModelMessage> messages,
                                               Consumer<String> deltaSink,
                                               ModelCallException cause) {
        log.warn("主模型调用耗尽：model={} reason={}",
                properties.getModel().getPrimary().getModelId(), cause.getMessage());
        if (Boolean.TRUE.equals(properties.getModel().getDegradeToSmall())) {
            try {
                ModelCallResult degraded = callSmall(messages);
                // 降级结果也推送给用户（此时是完整文本_one shot），保证渠道/前端有内容可显示
                if (degraded.getText() != null && !degraded.getText().isEmpty()) {
                    deltaSink.accept(degraded.getText());
                }
                log.info("降级小模型成功：model={}", properties.getModel().getSmall().getModelId());
                return degraded;
            } catch (ModelCallException de) {
                log.warn("降级小模型也失败：{}", de.getMessage());
            }
        }
        exhaustionCounter.increment();
        String fallback = properties.getModel().getFallbackText();
        deltaSink.accept(fallback);
        return new ModelCallResult(fallback, null, "FALLBACK");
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
                                          boolean stream) throws ModelCallException {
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
                HttpResponse<Stream<String>> response = client.send(request, HttpResponse.BodyHandlers.ofLines());
                int status = response.statusCode();
                if (status >= 400) {
                    ModelCallException failure = new ModelCallException(
                            "HTTP " + status + " model=" + endpoint.getModelId(), isRetryable(status));
                    if (!failure.isRetryable()) {
                        throw failure; // 4xx 立即失败
                    }
                    lastFailure = failure;
                    if (attempt < maxAttempts) {
                        retryCounter.increment();
                        continue;
                    }
                    throw failure;
                }
                // 状态正常：解析响应（流式逐行 / 非流式单行）
                return parseResponse(response.body(), stream, deltaSink);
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
    private ModelCallResult parseResponse(Stream<String> lines, boolean stream, Consumer<String> deltaSink)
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
                    JsonNode error = root.get("error");
                    if (error != null && !error.isNull()) {
                        throw new ModelCallException("模型返回错误：" + error.path("message").asText("unknown"), false);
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
                                deltaSink.accept(piece); // 逐片推送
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

        /** 构造模型调用异常；retryable 决定重试状态机是否继续尝试。 */
        public ModelCallException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        /** 供重试状态机读取：true=可重试（5xx/429），false=永久失败（如鉴权错误）。 */
        public boolean isRetryable() {
            return retryable;
        }
    }
}
