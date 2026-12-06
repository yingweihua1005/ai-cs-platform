package com.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 平台类型化配置（前缀 {@code ai.cs}）。
 *
 * <p>设计约束（CONSTITUTION §3）：
 * <ul>
 *   <li>全部走类型化配置，不散落 {@code @Value}——后期接 Apollo 时只需替换配置来源，不用改代码；</li>
 *   <li>关键地址与密钥必须显式提供，缺失即启动失败，由 {@link StartupConfigValidator} 统一校验，
 *       绝不允许「没有模型/没有工具也能启动」的静默降级；</li>
 *   <li>容量参数集中在此，全部有界可配，不在代码里写魔法值（tasks 0.7）。</li>
 * </ul>
 *
 * <p>本类是可变 JavaBean 形式（Spring Boot 宽松绑定需要 setter），但对外只读使用；
 * 业务代码通过构造器注入拿到同一个单例，不在运行期修改它。
 *
 * @author ai-cs-platform
 */
@ConfigurationProperties(prefix = "ai.cs")
public class AiCsProperties {

    /** 模型网关配置：主模型走对话主链路，小模型走旁路（守卫复核 / 摘要 / 蒸馏）。 */
    private Model model = new Model();

    /** MCP 工具服务配置：工具名与 schema 以其 tools/list 为唯一事实源。 */
    private Mcp mcp = new Mcp();

    /** 企业微信智能机器人（长连接模式）配置。 */
    private Wecom wecom = new Wecom();

    /** 容量与背压配置：全部有界，超限明确拒绝，不静默堆积。 */
    private Capacity capacity = new Capacity();

    public Model getModel() {
        return model;
    }

    public void setModel(Model model) {
        this.model = model;
    }

    public Mcp getMcp() {
        return mcp;
    }

    public void setMcp(Mcp mcp) {
        this.mcp = mcp;
    }

    public Wecom getWecom() {
        return wecom;
    }

    public void setWecom(Wecom wecom) {
        this.wecom = wecom;
    }

    public Capacity getCapacity() {
        return capacity;
    }

    public void setCapacity(Capacity capacity) {
        this.capacity = capacity;
    }

    /**
     * 模型网关配置。
     *
     * <p>主/小模型是两套独立配置实例，但共用同一套 OpenAI 兼容流式客户端实现（tasks 3.1）。
     * 两者端点不同：主模型在 {@code api.openai.com}（本地需出网代理），小模型在自建网关
     * {@code aigw.hnygtx.com}（可直连）。
     */
    public static class Model {

        /** 主模型：对话主链路。 */
        private Endpoint primary = new Endpoint();

        /** 小模型：守卫语义复核、会话摘要、记忆蒸馏等同步旁路，使用独立短超时预算。 */
        private Endpoint small = new Endpoint();

        public Endpoint getPrimary() {
            return primary;
        }

        public void setPrimary(Endpoint primary) {
            this.primary = primary;
        }

        public Endpoint getSmall() {
            return small;
        }

        public void setSmall(Endpoint small) {
            this.small = small;
        }
    }

    /**
     * 单个模型端点配置。
     *
     * <p>代理说明：主模型端点在境内直连不可达（实测返回 {@code CONNECT tunnel failed 502}），
     * 必须经本地代理；因此出向客户端要支持按端点配置代理。生产网络可直连时把 proxy-host 留空即可，
     * 不要把代理写死在代码里。
     */
    public static class Endpoint {

        /** OpenAI 兼容基础地址，需含 {@code /v1}，客户端会拼接 {@code /chat/completions}。 */
        private String baseUrl;

        /** 模型名，例如 {@code gpt-6-luna}、{@code agnes-2.5-flash}。 */
        private String modelId;

        /** 访问密钥。缺失即启动失败（fail-fast），不允许空密钥启动。 */
        private String apiKey;

        /** 出网代理主机；留空表示直连。 */
        private String proxyHost;

        /** 出网代理端口；proxyHost 为空时忽略。 */
        private Integer proxyPort;

        /** 单次请求超时（毫秒）。主链路与旁路使用不同预算，旁路必须显著更短。 */
        private Integer timeoutMs;

        /** 最大重试次数；仅对 5xx 与网络错误生效，4xx 不重试（tasks 3.2）。 */
        private Integer maxRetries;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getModelId() {
            return modelId;
        }

        public void setModelId(String modelId) {
            this.modelId = modelId;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getProxyHost() {
            return proxyHost;
        }

        public void setProxyHost(String proxyHost) {
            this.proxyHost = proxyHost;
        }

        public Integer getProxyPort() {
            return proxyPort;
        }

        public void setProxyPort(Integer proxyPort) {
            this.proxyPort = proxyPort;
        }

        public Integer getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(Integer timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        public Integer getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
        }
    }

    /**
     * MCP 工具服务配置。
     *
     * <p>启动时会对该地址做 {@code tools/list}，用返回的 name / description / inputSchema
     * 注册 Function Calling 定义；代码里不维护任何工具名清单或映射（CONSTITUTION §2）。
     */
    public static class Mcp {

        /** MCP server 地址，例如 {@code http://127.0.0.1:8081/mcp}。不可达则启动失败。 */
        private String baseUrl;

        /** 单次工具调用超时（毫秒）。超时以「工具失败结果」回喂模型，不中断整轮。 */
        private Integer timeoutMs;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public Integer getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(Integer timeoutMs) {
            this.timeoutMs = timeoutMs;
        }
    }

    /**
     * 企业微信智能机器人配置（长连接模式）。
     *
     * <p>长连接模式不需要公网域名、不需要 AES 加解密、不需要 access_token 体系，凭证只有两项。
     * 但官方规定「同一机器人同一时间只能保持一条有效长连接」，因此必须分布式选主
     * （见 design.md §4.7），多实例各自建连会互相踢抢。
     */
    public static class Wecom {

        /** 是否启用渠道。关闭时不建连、不做选主，便于本地只跑 HTTP + SSE 链路。 */
        private Boolean enabled = Boolean.FALSE;

        /** 机器人 BotID。启用渠道时缺失即启动失败。 */
        private String botId;

        /** 机器人 Secret。启用渠道时缺失即启动失败。 */
        private String secret;

        /** 长连接地址。 */
        private String wsUrl = "wss://openws.work.weixin.qq.com";

        /** 流式推送节流窗口（毫秒）：渠道限流 30 条/分钟，逐 token 推送会被打爆。 */
        private Integer streamFlushIntervalMs;

        /** 单次推送内容字节上限（UTF-8），超限按字节安全截断。 */
        private Integer maxContentBytes;

        /** 流式回复硬时限（毫秒）：从首次推送起必须在此时间内 finish，否则被服务端结束。 */
        private Integer streamDeadlineMs;

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }

        public String getBotId() {
            return botId;
        }

        public void setBotId(String botId) {
            this.botId = botId;
        }

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }

        public String getWsUrl() {
            return wsUrl;
        }

        public void setWsUrl(String wsUrl) {
            this.wsUrl = wsUrl;
        }

        public Integer getStreamFlushIntervalMs() {
            return streamFlushIntervalMs;
        }

        public void setStreamFlushIntervalMs(Integer streamFlushIntervalMs) {
            this.streamFlushIntervalMs = streamFlushIntervalMs;
        }

        public Integer getMaxContentBytes() {
            return maxContentBytes;
        }

        public void setMaxContentBytes(Integer maxContentBytes) {
            this.maxContentBytes = maxContentBytes;
        }

        public Integer getStreamDeadlineMs() {
            return streamDeadlineMs;
        }

        public void setStreamDeadlineMs(Integer streamDeadlineMs) {
            this.streamDeadlineMs = streamDeadlineMs;
        }
    }

    /**
     * 容量与背压配置。
     *
     * <p>所有池与队列都必须有界，并配明确拒绝策略：超容量时明确拒绝而不是堆积，
     * 否则高并发下会先耗尽内存再雪崩（design.md §5.3）。
     *
     * <p>注意：这里的绝对值是初版默认，{@code design.md} §9 的容量目标仍待拍板；
     * 拍板后只改配置不改代码。
     */
    public static class Capacity {

        /** 轮次执行线程池核心线程数。 */
        private Integer turnExecutorCoreSize;

        /** 轮次执行线程池最大线程数。 */
        private Integer turnExecutorMaxSize;

        /** 轮次执行队列容量；满则按拒绝策略拒绝并返回明确错误。 */
        private Integer turnExecutorQueueCapacity;

        /** 单租户并发轮次配额；打满只影响该租户，不影响其他租户。 */
        private Integer tenantMaxConcurrentTurns;

        /** 单用户每分钟可提交轮次数（限流）。 */
        private Integer userTurnsPerMinute;

        /** 会话租约 TTL（毫秒）；进程被 kill 后靠它自愈。 */
        private Integer sessionLeaseTtlMs;

        /** SSE 心跳间隔（毫秒）。 */
        private Integer sseHeartbeatMs;

        public Integer getTurnExecutorCoreSize() {
            return turnExecutorCoreSize;
        }

        public void setTurnExecutorCoreSize(Integer turnExecutorCoreSize) {
            this.turnExecutorCoreSize = turnExecutorCoreSize;
        }

        public Integer getTurnExecutorMaxSize() {
            return turnExecutorMaxSize;
        }

        public void setTurnExecutorMaxSize(Integer turnExecutorMaxSize) {
            this.turnExecutorMaxSize = turnExecutorMaxSize;
        }

        public Integer getTurnExecutorQueueCapacity() {
            return turnExecutorQueueCapacity;
        }

        public void setTurnExecutorQueueCapacity(Integer turnExecutorQueueCapacity) {
            this.turnExecutorQueueCapacity = turnExecutorQueueCapacity;
        }

        public Integer getTenantMaxConcurrentTurns() {
            return tenantMaxConcurrentTurns;
        }

        public void setTenantMaxConcurrentTurns(Integer tenantMaxConcurrentTurns) {
            this.tenantMaxConcurrentTurns = tenantMaxConcurrentTurns;
        }

        public Integer getUserTurnsPerMinute() {
            return userTurnsPerMinute;
        }

        public void setUserTurnsPerMinute(Integer userTurnsPerMinute) {
            this.userTurnsPerMinute = userTurnsPerMinute;
        }

        public Integer getSessionLeaseTtlMs() {
            return sessionLeaseTtlMs;
        }

        public void setSessionLeaseTtlMs(Integer sessionLeaseTtlMs) {
            this.sessionLeaseTtlMs = sessionLeaseTtlMs;
        }

        public Integer getSseHeartbeatMs() {
            return sseHeartbeatMs;
        }

        public void setSseHeartbeatMs(Integer sseHeartbeatMs) {
            this.sseHeartbeatMs = sseHeartbeatMs;
        }
    }
}
