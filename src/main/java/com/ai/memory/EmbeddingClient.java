package com.ai.memory;

import com.ai.config.AiCsProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Embedding 客户端（M2）：调 OpenAI 兼容 {@code /embeddings}，按配置校验向量维度。
 *
 * <p><b>实现约定</b>：与 {@code ModelGateway} 一致用 JDK21 原生 {@link HttpClient}——
 * 按端点配代理用 {@link ProxySelector} 最直观，且工程已验证这条路径（主模型走 7890 代理）。
 * 不引第三方 embedding SDK，避免多一套配置体系。
 *
 * <p><b>向量空间一致性</b>：写入与召回必须走同一模型（{@code ai.cs.memory.embedding-model}），
 * 否则 kNN 结果无意义。模型名写进 ES 文档，换模型时按版本差全量重建索引。
 *
 * <p><b>失败语义</b>：网络异常/非 2xx/向量维度不符一律抛 {@link EmbeddingException}，
 * 由调用方决定降级（本轮不注入）或补偿（留 PENDING 重试），本类不吞错、不造假向量。
 *
 * <p><b>多实例</b>：无状态单例，HttpClient 线程安全，指标走 Micrometer 全局注册。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmbeddingClient {

    private static final String HTTP_REASON = "http_[0-9]{3}";

    /** HTTP 成功状态下限（2xx）。 */
    private static final int HTTP_OK_MIN = 200;

    /** HTTP 成功状态上限（3xx 起视为失败）。 */
    private static final int HTTP_OK_MAX = 300;

    /** 连通性探测重试次数：启动期 fail-fast 判定（带退避），3 次都失败才判启动失败。 */
    private static final int PROBE_MAX_ATTEMPTS = 3;

    private final AiCsProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    /** 复用构造期建好的 HttpClient（线程安全），避免每请求新建连接。 */
    private HttpClient httpClient;

    /** 请求地址：baseUrl + /embeddings。 */
    private String endpoint;

    /** 成功/失败计数（可观测，不静默）。 */
    private Counter okCounter;
    private Counter failCounter;

    /**
     * 启动初始化：按配置构建带连接超时与可选代理的 HttpClient，拼出 /embeddings 端点，
     * 随后做真实探活（3 次重试，全失败即 fail-fast 拒绝启动，绝不用假向量顶替）。
     */
    @PostConstruct
    public void init() {
        AiCsProperties.Memory cfg = properties.getMemory();
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(cfg.getEmbeddingTimeoutMs()));
        String proxyHost = cfg.getEmbeddingProxyHost();
        if (cfg.isEmbeddingLocal()) {
            // 本地 Uvicorn 不处理 h2c 升级请求体。显式直连，避免系统代理收到用户输入。
            builder.version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY);
        } else if (proxyHost != null && !proxyHost.isBlank()) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(proxyHost, cfg.getEmbeddingProxyPort())));
        }
        this.httpClient = builder.build();
        this.endpoint = trimTrailingSlash(cfg.getEmbeddingBaseUrl()) + "/embeddings";
        this.okCounter = meterRegistry.counter("aics.memory.embedding.ok");
        this.failCounter = meterRegistry.counter("aics.memory.embedding.fail");
        log.info("EmbeddingClient 就绪：model={} dims={} endpoint={}（密钥不打印）",
                cfg.getEmbeddingModel(), cfg.getEmbeddingDims(), endpoint);
    }

    /**
     * 对单条文本求 embedding。
     *
     * @param text 输入文本（当前是用户消息，后续可扩展为记忆内容）
     * @return 浮点向量，长度恒等于配置的 dims
     * @throws EmbeddingException 调用失败、响应格式错误或维度不符
     */
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            throw new EmbeddingException("empty_input", "embedding 输入为空");
        }
        AiCsProperties.Memory cfg = properties.getMemory();
        try {
            String body = objectMapper.writeValueAsString(java.util.Map.of(
                    "model", cfg.getEmbeddingModel(),
                    "input", List.of(text)));

            var builder = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofMillis(cfg.getEmbeddingTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!cfg.isEmbeddingLocal()) {
                builder.header("Authorization", "Bearer " + cfg.getEmbeddingApiKey());
            }
            HttpRequest request = builder.build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < HTTP_OK_MIN || response.statusCode() >= HTTP_OK_MAX) {
                failCounter.increment();
                throw new EmbeddingException("http_" + response.statusCode(),
                        "embedding HTTP " + response.statusCode());
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode vectorNode = root.path("data").path(0).path("embedding");
            if (!vectorNode.isArray()) {
                failCounter.increment();
                throw new EmbeddingException("bad_response", "embedding 响应缺 data[0].embedding 数组");
            }
            float[] vector = new float[vectorNode.size()];
            for (int i = 0; i < vectorNode.size(); i++) {
                vector[i] = (float) vectorNode.get(i).asDouble();
            }
            if (vector.length != cfg.getEmbeddingDims()) {
                failCounter.increment();
                throw new EmbeddingException("dim_mismatch",
                        "embedding 维度 " + vector.length + " != 配置 " + cfg.getEmbeddingDims());
            }
            okCounter.increment();
            return vector;
        } catch (EmbeddingException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failCounter.increment();
            throw new EmbeddingException("interrupted", "embedding 调用被中断", e);
        } catch (Exception e) {
            failCounter.increment();
            throw new EmbeddingException("io_error", "embedding 调用失败: " + e.getMessage(), e);
        }
    }

    /**
     * startup 探活：真实调用 embedding，不可达即启动失败（fail-fast）。
     *
     * <p>带 3 次重试（间隔 1s/2s）：瞬时网络抖动（如代理 SSL handshake 偶发失败）
     * 不应让服务起不来；持续失败才判定依赖真不可用。这与运行期调用不重试是两回事——
     * 运行期由主链路 degradation 语义兜底，启动期必须确认依赖真实可用。
     */
    public void probe() {
        EmbeddingException last = null;
        for (int attempt = 1; attempt <= PROBE_MAX_ATTEMPTS; attempt++) {
            try {
                float[] v = embed("connectivity probe");
                if (v.length != properties.getMemory().getEmbeddingDims()) {
                    throw new EmbeddingException("probe_dim_mismatch", "探活返回维度不符");
                }
                return;
            } catch (EmbeddingException e) {
                last = e;
                log.warn("embedding 探活第 {} 次失败：{}", attempt, e.getMessage());
                if (attempt < 3) {
                    try {
                        Thread.sleep(1000L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new IllegalStateException("embedding 探活 3 次均失败，拒绝启动：" + last.getMessage(), last);
    }

    /** 去掉 baseUrl 结尾斜杠，避免拼出 "//embeddings"；null 原样返回。 */
    private static String trimTrailingSlash(String s) {
        return s != null && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** 只投影可识别的失败类型，避免上游响应体或数据库异常中的用户输入外泄。 */
    public static String failureNote(Exception failure) {
        if (failure instanceof EmbeddingException embed) {
            String reason = embed.getReason();
            if (reason != null && reason.matches(HTTP_REASON)) {
                return "向量服务返回 HTTP " + reason.substring("http_".length());
            }
            if (embed.getCause() instanceof java.net.http.HttpTimeoutException) {
                return "向量请求超时";
            }
            switch (String.valueOf(reason)) {
                case "dim_mismatch":
                    return "返回向量维度与索引配置不符";
                case "bad_response":
                    return "向量响应缺少 embedding";
                case "interrupted":
                    return "向量请求被中断";
                default:
                    return "向量请求或解析失败";
            }
        }
        if (failure instanceof org.springframework.dao.DataAccessException) {
            return "数据库读写失败";
        }
        return "记忆依赖调用失败";
    }

    /** Embedding 领域异常：携带机器可读的 reason，便于上层分类降级与告警。 */
    public static class EmbeddingException extends RuntimeException {
        private final String reason;

        /** 构造不含 cause 的领域异常；reason 供上层分类降级与告警。 */
        public EmbeddingException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        /** 构造携带 cause 的领域异常，保留原始堆栈便于排障。 */
        public EmbeddingException(String reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        /** 机器可读失败原因（timeout / auth / http_5xx 等），供上层判定是否可降级。 */
        public String getReason() {
            return reason;
        }
    }
}
