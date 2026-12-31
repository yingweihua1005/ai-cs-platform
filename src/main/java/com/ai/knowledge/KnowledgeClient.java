package com.ai.knowledge;

import com.ai.config.AiCsProperties;
import com.ai.knowledge.KnowledgeUnavailableException.Reason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 8083 知识检索客户端（R2）。
 *
 * <p><b>定位边界（CONSTITUTION §10）</b>：本类只做「请求构造 + 响应解析 + 失败分类」。
 * 平台<b>不做</b>向量化 / embedding / 建索引 / 分块 / rerank / 召回排序 / 知识存储——
 * 那些全部在 8083 内部（{@code SearchPipelineService} / {@code ContextPackService}）。
 * 本类与 {@code EmbeddingClient}（M2 长期记忆）**没有**任何继承或复用关系，只借鉴其
 * JDK 21 {@link HttpClient} 的写法（构造期建客户端、连接超时与请求超时分离）。
 *
 * <p><b>为什么必须先判业务码</b>：实测 8083 的**业务错误也返回 HTTP 200**（空 query 返回
 * 200 + {@code code=4100}）。只看 HTTP 状态码会把业务失败当成功，把空结果喂给模型——
 * 模型会当成「知识库里没有」从而编造政策。因此解析的第一步是判 {@code code == 0}。
 *
 * <p><b>取值单一来源</b>（design §2 D-R2-4，用户拍板）：{@code topK} 与 {@code budget}
 * 恒取配置，本类方法签名**不接收**这两个参数——模型与工具层都改不了，召回体积可预算。
 *
 * <p><b>不做 Query 改写</b>（D2，用户拍板）：{@code query} 逐字符原样放进请求体，
 * 本类不含任何 LLM 调用、同义词表或多视角拆分实现。
 *
 * <p><b>多实例</b>：本类无状态（{@link HttpClient} 线程安全、指标走 Micrometer 全局注册），
 * 不持有任何跨请求可变字段。熔断器状态在 {@link KnowledgeResilienceConfig}，属有意的
 * 进程内局部状态（design §5 已显式承认）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeClient {

    /** HTTP 成功状态下限（2xx）。 */
    private static final int HTTP_OK_MIN = 200;

    /** HTTP 成功状态上限（3xx 起视为失败）。 */
    private static final int HTTP_OK_MAX = 300;

    /** 8083 业务成功码；非 0 一律视为业务失败（即使 HTTP 200）。 */
    private static final int BIZ_OK = 0;

    /** 8083 鉴权失败业务码（配合 HTTP 401 归类为 AUTH）。 */
    private static final int BIZ_UNAUTHORIZED = 4001;

    /** HTTP 401 Unauthorized：凭证错误或失效，不会自愈，必须告警且不重试。 */
    private static final int HTTP_UNAUTHORIZED = 401;

    /** HTTP 403 Forbidden：凭证有效但无权限（如 data_scopes 不含目标文档），同样不重试。 */
    private static final int HTTP_FORBIDDEN = 403;

    /** HTTP 429 Too Many Requests：8083 侧限流或配额耗尽；重试只会加剧限流，不重试。 */
    private static final int HTTP_TOO_MANY_REQUESTS = 429;

    /** HTTP 5xx 下限：服务端故障，可能瞬时，值得重试。 */
    private static final int HTTP_SERVER_ERROR_MIN = 500;

    /** 契约必需字段名：判定。缺失即视为契约漂移，不能当成功处理。 */
    private static final String FIELD_DECISION = "decision";

    /** 启动探活用的假 docId：8083 的 related-cases 对不存在的 docId 返回空列表且无检索副作用。 */
    private static final String PROBE_DOC_ID = "__startup_probe__";

    /** 探活重试次数：瞬时抖动不应让服务起不来，持续失败才判依赖不可用。 */
    private static final int PROBE_MAX_ATTEMPTS = 3;

    /** 上游响应体截断长度：日志只留摘要，防大段响应或敏感内容写进日志。 */
    private static final int LOG_BODY_MAX = 200;

    /**
     * TCP 连接超时（毫秒），与请求超时解耦。
     *
     * <p>本机/同机房 8083 建连是毫秒级，2000ms 足够覆盖偶发抖动；
     * 再大只会让「8083 没起来」这类硬失败慢一点暴露。
     */
    private static final long CONNECT_TIMEOUT_MS = 2000L;

    private final AiCsProperties properties;
    private final ObjectMapper objectMapper;

    /** 构造期建好的 HttpClient（线程安全），避免每请求新建连接。 */
    private HttpClient httpClient;

    /** 检索端点：baseUrl + /api/v1/integration/context/pack。 */
    private String packEndpoint;

    /** 探活端点：baseUrl + /api/v1/integration/eval/related-cases。 */
    private String probeEndpoint;

    /**
     * 启动初始化：按配置构建 HttpClient（连接超时与请求超时分离），拼出检索与探活端点。
     *
     * <p>不在此处做探活——探活由 {@link com.ai.config.StartupConfigValidator} 在
     * 配置校验通过后统一发起，与 M2 的 ES/embedding 探活同一时机，避免启动被外部抖动误杀。
     */
    @PostConstruct
    public void init() {
        AiCsProperties.Knowledge cfg = properties.getKnowledge();
        // 连接超时固定 2000ms，不随请求超时放大：连不上应快速失败。
        // 不能取 timeoutMs 的一半——请求超时按冷启动首调（实测 4791ms）放大到 8000 后，
        // 一半就是 4000ms，端口不通时会把「8083 没起来」拖成 4 秒才发现，
        // 而这类失败在熔断统计里与「8083 慢」同权重，拖慢熔断收敛。
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
                .build();
        String base = trimTrailingSlash(cfg.getBaseUrl());
        this.packEndpoint = base + "/api/v1/integration/context/pack";
        this.probeEndpoint = base + "/api/v1/integration/eval/related-cases?docId=" + PROBE_DOC_ID;
        log.info("KnowledgeClient 就绪：endpoint={} topK={} budget={} timeoutMs={}（凭证不打印）",
                packEndpoint, cfg.getTopK(), cfg.getBudget(), cfg.getTimeoutMs());
    }

    /**
     * 执行一次知识检索。
     *
     * <p>调用链：工具层 {@link KnowledgeTools} → 本方法 → 8083。失败一律抛
     * {@link KnowledgeUnavailableException}，由 SDK 转为 {@code ToolResultState.ERROR}
     * （**绝不**返回空结果冒充「无命中」）。
     *
     * @param query 检索词，**逐字符原样**送 8083（平台不做任何改写，D2）
     * @return 8083 的判定与证据块原样解析结果
     * @throws KnowledgeUnavailableException 连接失败/超时/非 2xx/业务码非 0/响应格式错误
     */
    public KnowledgePackResult search(String query) {
        AiCsProperties.Knowledge cfg = properties.getKnowledge();
        String body = buildRequestBody(query, cfg);
        HttpRequest request = HttpRequest.newBuilder(URI.create(packEndpoint))
                // 请求超时独立于连接超时：连上之后 8083 处理慢也要有界
                .timeout(Duration.ofMillis(cfg.getTimeoutMs()))
                .header("Content-Type", "application/json")
                .header("X-Client-Key", cfg.getClientKey())
                .header("X-Client-Secret", cfg.getClientSecret())
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            // 超时与连接失败必须分开归因：超时说明 8083 在跑但慢，连接失败说明它没起来
            throw new KnowledgeUnavailableException(Reason.TIMEOUT, "timeoutMs=" + cfg.getTimeoutMs(), e);
        } catch (ConnectException e) {
            throw new KnowledgeUnavailableException(Reason.CONNECT, null, e);
        } catch (InterruptedException e) {
            // 恢复中断标志：轮次取消靠这个信号让上层感知，不恢复会让取消静默失效
            Thread.currentThread().interrupt();
            throw new KnowledgeUnavailableException(Reason.INTERRUPTED, null, e);
        } catch (IOException e) {
            // 其余 IO 异常（含 UnknownHost）：统一归为连接失败，不细分避免过度分类
            throw new KnowledgeUnavailableException(Reason.CONNECT, e.getClass().getSimpleName(), e);
        }

        return parseResponse(response);
    }

    /**
     * 构造请求体：只含 {@code query} / {@code topK} / {@code budget}（{@code kb} 非空时才加）。
     *
     * <p><b>为什么手写 ObjectNode 而不是用 Map</b>：需要「{@code kb} 为 null 时不序列化该字段」
     * 的精确控制——{@code Map.of} 不接受 null 值，而带 null 的 Map 会被序列化成
     * {@code "kb":null}，8083 侧可能把它当成「指定了空空间」而非「不指定」。
     *
     * <p>请求体**不含**任何改写相关字段、**不含**任何身份字段（身份由凭证决定）。
     *
     * @param query 检索词，原样写入
     * @param cfg   知识检索配置，topK 与 budget 的唯一来源
     * @return JSON 字符串
     */
    private String buildRequestBody(String query, AiCsProperties.Knowledge cfg) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("query", query);
        root.put("topK", cfg.getTopK());
        root.put("budget", cfg.getBudget());
        // kb 留空表示「不指定空间」，由 8083 按调用方租户可见范围全量检索；
        // 此时**不写该字段**，避免 8083 把 null 误当成指定了空空间。
        if (cfg.getKb() != null && !cfg.getKb().isBlank()) {
            root.put("kb", cfg.getKb());
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (IOException e) {
            // 请求体构造失败属平台侧缺陷（字段都是基本类型，正常不可能失败），按格式错误处理
            throw new KnowledgeUnavailableException(Reason.MALFORMED_RESPONSE, "request_body", e);
        }
    }

    /**
     * 解析响应：先判 HTTP 状态码，再判业务码，最后才解析业务数据。
     *
     * <p>顺序不能颠倒：HTTP 层失败时响应体往往是错误页或空，解析它没有意义；
     * 业务码非 0 时 {@code data} 可能为 null（实测 401 响应 {@code data=null}），
     * 直接取字段会 NPE。
     *
     * @param response 8083 的原始响应
     * @return 解析后的判定与证据块
     * @throws KnowledgeUnavailableException 任一层判定失败
     */
    private KnowledgePackResult parseResponse(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            // 凭证失效是必须立刻告警的故障：它不会自愈，且会表现为「全平台无知识」
            log.error("8083 检索鉴权失败：HTTP {}（凭证错误或失效，请核对 KB_CS_SECRET）", status);
            throw new KnowledgeUnavailableException(Reason.AUTH, "http_" + status);
        }
        if (status == HTTP_TOO_MANY_REQUESTS) {
            // 8083 侧限流/配额耗尽：不重试（重试只会加剧限流），直接如实告知不可用
            log.warn("8083 检索被限流：HTTP 429 retryAfter={}",
                    response.headers().firstValue("Retry-After").orElse("n/a"));
            throw new KnowledgeUnavailableException(Reason.RATE_LIMITED, "http_429");
        }
        if (status >= HTTP_SERVER_ERROR_MIN) {
            log.warn("8083 检索服务端故障：HTTP {} body={}", status, truncate(response.body()));
            throw new KnowledgeUnavailableException(Reason.HTTP_5XX, "http_" + status);
        }
        if (status < HTTP_OK_MIN || status >= HTTP_OK_MAX) {
            throw new KnowledgeUnavailableException(Reason.HTTP_4XX, "http_" + status);
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(response.body());
        } catch (IOException e) {
            log.warn("8083 响应体非合法 JSON：body={}", truncate(response.body()));
            throw new KnowledgeUnavailableException(Reason.MALFORMED_RESPONSE, "json_parse", e);
        }

        int code = root.path("code").asInt(-1);
        if (code != BIZ_OK) {
            // 关键：8083 业务错误也返回 HTTP 200，只看状态码会把业务失败当成功
            if (code == BIZ_UNAUTHORIZED) {
                log.error("8083 检索鉴权失败：业务码 {}（凭证错误或失效）", code);
                throw new KnowledgeUnavailableException(Reason.AUTH, "biz_" + code);
            }
            log.warn("8083 检索业务失败：code={} message={}", code, truncate(root.path("message").asText("")));
            throw new KnowledgeUnavailableException(Reason.BIZ_ERROR, "biz_" + code);
        }

        JsonNode data = root.path("data");
        // decision 是契约必需字段：缺失说明 8083 契约漂移，此时**不能**当成功处理——
        // 没有判定就喂证据块，模型会失去「能不能凭引用块作答」的依据。
        if (data.isMissingNode() || data.isNull()
                || data.path(FIELD_DECISION).asText("").isBlank()) {
            log.warn("8083 响应缺 data.decision（契约漂移）：body={}", truncate(response.body()));
            throw new KnowledgeUnavailableException(Reason.MALFORMED_RESPONSE, "missing_decision");
        }

        return toResult(data);
    }

    /**
     * 把 8083 的 {@code data} 节点映射为类型化结果。
     *
     * <p><b>原样透传纪律</b>（spec Req 3）：{@code decision} / {@code confidence} /
     * {@code guidance} / {@code packed} / {@code blocks[]} 一律照抄，不改写、不裁剪、不重排。
     *
     * @param data 8083 响应的 data 节点（已确认非空且含 decision）
     * @return 类型化检索结果
     */
    private KnowledgePackResult toResult(JsonNode data) {
        List<KnowledgePackResult.Block> blocks = new ArrayList<>();
        JsonNode blockArray = data.path("blocks");
        if (blockArray.isArray()) {
            for (JsonNode b : blockArray) {
                blocks.add(new KnowledgePackResult.Block(
                        b.path("citation").asInt(0),
                        b.path("refId").asText(""),
                        b.path("documentId").asText(""),
                        b.path("chunkId").asText(""),
                        b.path("title").asText(""),
                        b.path("section").asText(""),
                        b.path("chunkIndex").asInt(0),
                        b.path("score").asDouble(0.0),
                        b.path("chars").asInt(0),
                        b.path("content").asText(""),
                        b.path("excerpt").asText("")));
            }
        }
        List<String> conflicts = new ArrayList<>();
        JsonNode conflictArray = data.path("conflicts");
        if (conflictArray.isArray()) {
            for (JsonNode c : conflictArray) {
                conflicts.add(c.asText(""));
            }
        }
        return new KnowledgePackResult(
                data.path("query").asText(""),
                data.path(FIELD_DECISION).asText(""),
                data.path("confidence").asText(""),
                data.path("guidance").asText(""),
                data.path("packed").asText(""),
                blocks,
                conflicts,
                data.path("totalChars").asInt(0),
                data.path("truncated").asBoolean(false),
                data.path("blockCount").asInt(blocks.size()),
                data.path("droppedBlocks").asInt(0),
                data.path("elapsedMs").asLong(0L),
                data.path("topK").asInt(0));
    }

    /**
     * 启动探活：真实调用 8083 的无副作用端点，确认凭证与连通性。
     *
     * <p><b>为什么不用检索端点探活</b>：{@code context/pack} 会真实走一遍检索管线并写
     * {@code kb_call_log} 审计，启动时平白产生一条无意义调用；{@code related-cases} 对
     * 不存在的 docId 返回空列表、**无检索副作用**，且同样走 {@code ApiKeyFilter} 验凭证
     * ——既能验连通又能验凭证，是探活的正确选择。
     *
     * <p>带 3 次重试（间隔 1s/2s）：瞬时抖动不应让服务起不来，持续失败才判依赖不可用。
     * 这与运行期不重试是两回事——启动期必须确认依赖真实可用。
     *
     * <p><b>凭证错误（401/403）不重试</b>：重试 3 次结果必然一样，只会白拖启动 3 秒
     * 并刷 3 条无意义告警。因此鉴权失败在 try 块<b>之外</b>直接抛出——放在 try 里会被
     * 下面的 {@code catch (Exception)} 吞掉转成「可重试失败」，注释与实现就背离了。
     *
     * @throws IllegalStateException 凭证错误（立即）或 3 次均失败时抛出，导致进程启动失败
     */
    public void probe() {
        Exception last = null;
        for (int attempt = 1; attempt <= PROBE_MAX_ATTEMPTS; attempt++) {
            HttpResponse<String> response;
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(probeEndpoint))
                        .timeout(Duration.ofMillis(properties.getKnowledge().getTimeoutMs()))
                        .header("X-Client-Key", properties.getKnowledge().getClientKey())
                        .header("X-Client-Secret", properties.getKnowledge().getClientSecret())
                        .GET()
                        .build();
                response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("8083 探活被中断", e);
            } catch (Exception e) {
                // 只有网络层故障（连不上/超时/读失败）才值得重试：这些可能是瞬时抖动
                last = e;
                log.warn("8083 知识检索探活第 {} 次失败：{}", attempt, e.getClass().getSimpleName());
                if (attempt < PROBE_MAX_ATTEMPTS) {
                    sleepBetweenProbes(attempt);
                }
                continue;
            }

            // ---- 以下判定必须在 try 之外：鉴权失败要立刻终止，不能进重试循环 ----
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                // 消息只说「核对哪个键」，绝不回显密钥本身
                throw new IllegalStateException("8083 探活鉴权失败（HTTP " + status
                        + "），请核对 KB_CS_SECRET 与 ai.cs.knowledge.client-key");
            }
            if (status >= HTTP_OK_MIN && status < HTTP_OK_MAX) {
                return;
            }
            // 其它非 2xx（如 404 端点不存在、500）可能是 8083 正在重启/发布，值得重试
            last = new IllegalStateException("8083 探活返回 HTTP " + status);
            log.warn("8083 知识检索探活第 {} 次失败：HTTP {}", attempt, status);
            if (attempt < PROBE_MAX_ATTEMPTS) {
                sleepBetweenProbes(attempt);
            }
        }
        throw new IllegalStateException("8083 知识检索探活 " + PROBE_MAX_ATTEMPTS
                + " 次均失败，拒绝启动（fail-fast）："
                + (last == null ? "unknown" : last.getClass().getSimpleName()), last);
    }

    /**
     * 探活两次尝试之间的退避等待（线性退避：第 1 次等 1s、第 2 次等 2s）。
     *
     * <p>抽成方法只为让 {@link #probe()} 的两条重试分支共用同一套退避与中断处理，
     * 避免两处各写一遍后出现「一边恢复了中断标志、一边没恢复」的漂移。
     *
     * @param attempt 刚失败的是第几次尝试（从 1 起），决定本次等待时长
     * @throws IllegalStateException 等待期间线程被中断（此时探活无意义，直接终止）
     */
    private static void sleepBetweenProbes(int attempt) {
        try {
            Thread.sleep(1000L * attempt);
        } catch (InterruptedException ie) {
            // 必须恢复中断标志：启动期被中断（Ctrl-C / SIGTERM）要让上层感知
            Thread.currentThread().interrupt();
            throw new IllegalStateException("8083 探活被中断", ie);
        }
    }

    /** 去掉 baseUrl 结尾斜杠，避免拼出 "//api/v1/..."；null 原样返回。 */
    private static String trimTrailingSlash(String s) {
        return s != null && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** 上游响应体截断到 200 字符：日志只留摘要，防大段响应或敏感内容写进日志。 */
    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > LOG_BODY_MAX ? s.substring(0, LOG_BODY_MAX) + "…" : s;
    }
}
