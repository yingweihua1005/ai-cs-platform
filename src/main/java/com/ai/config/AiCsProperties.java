package com.ai.config;

import java.util.List;
import lombok.Data;
import lombok.ToString;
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
 * <p>为什么用 {@code @Data}：本类及其 5 个嵌套类共 58 个 getter/setter 纯属样板代码，
 * 手写只会增加维护噪音。{@code @Data} 生成的 setter 正是 Spring Boot 配置绑定所需的，
 * 不存在「为了 Lombok 而放宽不可变性」的问题。
 *
 * <p>安全提示：{@code @Data} 会生成 {@code toString()}，默认包含全部字段。
 * 因此含密钥的字段（{@link Endpoint#getApiKey()}、{@link Wecom#getSecret()}）
 * 已用 {@code @ToString.Exclude} 排除，避免配置对象被打印时密钥进日志
 * （CONSTITUTION §3 禁止密钥入日志）。新增敏感字段时必须同步加该注解。
 *
 * @author ai-cs-platform
 */
@Data
@ConfigurationProperties(prefix = "ai.cs")
public class AiCsProperties {

    /** 模型网关配置：主模型走对话主链路，小模型走旁路（守卫复核 / 摘要 / 蒸馏）。 */
    private Model model = new Model();
    /** 评测通道独立于普通客服，默认关闭。 */
    private Evaluation evaluation = new Evaluation();

    /** 目标、授权及凭证。通道和签名密钥须独立。 */
    @Data
    public static class Evaluation {
        private boolean enabled;
        private long tenantId;
        private long accountId;
        private long grantVersion;
        private String projectKey;
        private String targetKey;
        private String principalRef;
        private String environment;
        private String revision;
        private String build;
        private String keyId;
        @ToString.Exclude
        private String channel;
        @ToString.Exclude
        private String signingKey;

        /** 配置过的评测租户始终保留，关闭协议也不能放行旧身份走普通入口。 */
        public boolean reserved(Long tenant) {
            return tenantId > 0 && tenant != null && tenantId == tenant;
        }

        /** 只有完整的服务端身份匹配才允许进入专用通道，客户端协议头不能指定身份。 */
        public boolean accepts(Long tenant, String user) {
            return enabled && reserved(tenant) && Long.toString(accountId).equals(user);
        }
    }

    /** MCP 工具服务配置：工具名与 schema 以其 tools/list 为唯一事实源。 */
    private Mcp mcp = new Mcp();

    /** 上下文压缩配置（tasks 4.2）：SDK ConversationCompactor 的触发阈值显式化，不硬编码。 */
    private Compaction compaction = new Compaction();

    /**
     * 会话上下文生命周期配置（2026-12-12 修复 2/4）：热状态冷启动恢复条数与空闲 TTL。
     */
    private Context context = new Context();

    /** 长期记忆配置（M2）：MySQL 事实源 + ES 向量召回 + embedding。 */
    private Memory memory = new Memory();

    /** 会话蒸馏配置（M3）：空闲超时触发 + 异步小模型蒸馏 + 失败重试。 */
    private Distillation distillation = new Distillation();

    /** 输入守卫配置（tasks §5）：三级判定 + 语义复核 + 结构隔离 + 输出打码。 */
    private Guard guard = new Guard();

    /** 企业微信智能机器人（长连接模式）配置。 */
    private Wecom wecom = new Wecom();

    /** 容量与背压配置：全部有界，超限明确拒绝，不静默堆积。 */
    private Capacity capacity = new Capacity();

    /** token 计量与用户日限额配置（tasks 3.4）：三层账本，平台对账 + 用户防滥用。 */
    private Token token = new Token();

    /** 轮次取消配置（tasks 2.10）：取消标志 TTL 与事件循环轮询兜底间隔。 */
    private Turn turn = new Turn();

    /** 主 Agent 路由配置。 */
    private Agent agent = new Agent();

    /** 知识检索配置（R2）：以 HTTP 客户端方式调用 8083 的 RAG 能力，总开关默认关闭。 */
    private Knowledge knowledge = new Knowledge();

    /** 主 Agent 的结构化意图与只读工具约束。 */
    @Data
    public static class Agent {
        private Routing routing = new Routing();

        /** 按稳定领域代码合并配置，新增领域无需重新声明其他领域。 */
        private java.util.Map<String, Domain> domains = new java.util.LinkedHashMap<>();

        /** 只读详情授权策略。实际名称、入参定义及描述仍取自 MCP 服务。 */
        @Data
        public static class Domain {
            private boolean enabled;
            private String agentId;
            private String label;
            private String description;
            private String prompt;
            private String client;
            private String field;
            private String idPattern;
            private String receiptId;
            private String receiptStatus;
            /** 同一对象可选择的其他只读契约，所有字段均须由真实工具及回执核实。 */
            private java.util.List<ReadContract> additionalReads = java.util.List.of();
        }

        /** 每项仅允许一个受信来源和一个业务参数，不授予跨对象权限。 */
        @Data
        public static class ReadContract {
            private String client;
            private String field;
            private String receiptId;
            private String receiptStatus;
        }

        /** 实例共享同一配置，跨轮任务状态仅从数据库读取。 */
        @Data
        public static class Routing {
            /** 待补和焦点独立过期，防止无关对话续命。 */
            private int pendingSeconds = 300;
            private int focusSeconds = 600;
            private int focusTurns = 5;
            /** 首次决策和回复暂存上限。 */
            private int maxAnswerChars = 32768;
            /** 挂起远端详情读取时仍须通过路由校验。 */
            private boolean suspendReads;
            /** 每轮首批动作数上限。 */
            private int maxSubtasks = 3;
            /** 每轮最多可启动的领域子 Agent 数量，零表示只开放直接工具调用。 */
            private int maxDelegations = 3;
            /** 一个领域子 Agent 的总时限，包含选工具、远端等待和后续推理。 */
            private int branchTimeoutSeconds = 15;
            /** 包含最后一次仅输出结论的推理。 */
            private int branchMaxIters = 4;
        }
    }

    /**
     * 模型网关配置。
     *
     * <p>主/小模型是两套独立配置实例，但共用同一套 OpenAI 兼容流式客户端实现（tasks 3.1）。
     * 两者端点不同：主模型在 {@code api.openai.com}（本地需出网代理），小模型在自建网关
     * {@code your-ai-gateway.example.com}（可直连）。
     */
    @Data
    public static class Model {

        /** 主模型：对话主链路。 */
        private Endpoint primary = new Endpoint();

        /** 小模型：守卫语义复核、会话摘要、记忆蒸馏等同步旁路，使用独立短超时预算。 */
        private Endpoint small = new Endpoint();

        /**
         * 主模型全部路径耗尽后的兜底话术（tasks 3.2）。
         *
         * <p>必须是配置中的可读文案，禁止把裸异常堆栈或英文报错抛给用户。
         * 主模型重试耗尽后返回，轮次据此落失败终态并向用户推送本话术。
         */
        private String fallbackText;
    }

    /**
     * 单个模型端点配置。
     *
     * <p>代理说明：主模型端点在境内直连不可达（实测返回 {@code CONNECT tunnel failed 502}），
     * 必须经本地代理；因此出向客户端要支持按端点配置代理。生产网络可直连时把 proxy-host 留空即可，
     * 不要把代理写死在代码里。
     */
    @Data
    public static class Endpoint {

        /** OpenAI 兼容基础地址，需含 {@code /v1}，客户端会拼接 {@code /chat/completions}。 */
        private String baseUrl;

        /** 模型名，例如 {@code gpt-6-luna}、{@code agnes-2.5-flash}。 */
        private String modelId;

        /**
         * 访问密钥。缺失即启动失败（fail-fast），不允许空密钥启动。
         *
         * <p>{@code @ToString.Exclude} 必须保留：本类由 {@code @Data} 生成 toString，
         * 若不排除该字段，任何一次 {@code log.info("配置={}", properties)} 都会把密钥写进日志。
         */
        @ToString.Exclude
        private String apiKey;

        /** 出网代理主机；留空表示直连。 */
        private String proxyHost;

        /** 出网代理端口；proxyHost 为空时忽略。 */
        private Integer proxyPort;

        /** 单次请求超时（毫秒）。主链路与旁路使用不同预算，旁路必须显著更短。 */
        private Integer timeoutMs;

        /** 最大重试次数；仅对 5xx 与网络错误生效，4xx 不重试（tasks 3.2）。 */
        private Integer maxRetries;

        /**
         * 单次调用的输出 token 上限（tasks 3.4）。
         *
         * <p>两个真实模型（gpt-6-luna / agnes-2.5-flash）都兼容 max_completion_tokens 参数；
         * 注意主模型是 reasoning 型，输出预算过小会导致 content 为空（token 消耗在推理上），
         * 因此主模型预算要给足。有界预算是防止单轮把 token 烧穿的必要护栏。
         */
        private Integer maxCompletionTokens;

        /**
         * 推理力度（reasoning_effort），可空。
         *
         * <p>实测约束（2026-12-06）：gpt-6-luna 这类 reasoning 模型在 /v1/chat/completions
         * 端点上，服务端会默认应用 reasoning_effort；一旦请求携带 function tools（HarnessAgent
         * 自带 session_history / memory_save 等 23 个工具）就会 400：
         * "Function tools with reasoning_effort are not supported"。
         * API 官方建议二选一：换 /v1/responses 端点，或显式设 reasoning_effort=none。
         * 本配置即后者的入口；留空表示不发送该参数（小模型等无需设置）。
         */
        private String reasoningEffort;
    }

    /**
     * 上下文压缩配置（tasks 4.2，design-context-memory.md §3.1）。
     *
     * <p>SDK 默认是「动态触发」：模型上报上下文窗口则按 window-20k，否则 fallback 到
     * 160k token / 50 条消息才压——对客服场景等于接近爆窗才管，token 成本先涨上去。
     * 这里显式给预算（主流做法：token 预算 + 摘要替换旧历史 + 保留带）。
     */
    @Data
    public static class Compaction {

        /** 触发压缩的上下文 token 预算。生产默认 32k（客服会话远小于此即触发，成本可控）。 */
        private Integer triggerTokens = 32_000;

        /**
         * 压缩后原样保留的最近消息 token 带宽（keep band）。
         * 答复连贯性依赖保留带内的原文，太小会丢近期指代；默认 8k。
         */
        private Integer keepTokens = 8_000;

        /** 按消息条数触发压缩（可空=只用 token 阈值）。E2E 验证时临时设 2，生产留空。 */
        private Integer triggerMessages;

        /**
         * 收益守卫最小收缩率（tasks 4.2）：压缩后 token 必须小于原来的 {@code (1 - ratio)}。
         * 默认 0.30 对应原判据「压缩后 ≥ 原 70% 则还原」。0=不检查收缩（仅 E2E 对照用）。
         */
        private Double minShrinkRatio = 0.30;

        /** 收益守卫连续失败熔断阈值：达到后本会话暂停自动压缩，默认 3（Claude Code 生产值）。 */
        private Integer maxConsecutiveFailures = 3;

        /** 失败计数 Redis TTL（小时）：兜底自动清零，避免永久熔断。默认 24。 */
        private Integer failureTtlHours = 24;
    }

    /**
     * 会话上下文生命周期配置（2026-12-12 修复 2/4）。
     *
     * <p>恢复路径：Redis 热状态缺失时从 MySQL 最近 SUCCEEDED 轮次重建上下文；
     * 空闲 TTL：长期无活动的热状态可被单执行者清理，事实源 MySQL turn 不动。
     */
    @Data
    public static class Context {
        /**
         * 冷启动恢复读取的最近 SUCCEEDED 轮次上限（按时间正序重建）。
         * 有界防止一次注入撑爆模型输入，默认 10。
         */
        private Integer recoveryTurnLimit = 10;

        /**
         * 冷启动恢复注入的 token 硬预算（2026-12-12 修复 6）。
         *
         * <p>条数上限防不住爆窗：客服单轮答复可以很长，10 轮累积足以超过压缩触发阈值
         * （trigger-tokens=32k），而冷启动这一轮若恢复内容排在压缩守卫之后则完全无保护。
         * 本预算从最新轮往旧累加，超预算的整轮丢弃；连最新一轮都超预算则完全不注入。
         *
         * <p>留空（null）时回落到 {@code ai.cs.compaction.keep-tokens}——恢复进来的原文与
         * 压缩后保留的原文同属「近期原文带宽」，共用一个口径最自洽。默认不写死具体值，
         * 以免两处阈值漂移。
         */
        private Integer recoveryMaxTokens;

        /**
         * 会话 AgentState 空闲 TTL（小时）：OBJECT IDLETIME 超此值且无租约持有才可被清理，默认 48。
         */
        private Integer agentStateIdleTtlHours = 48;

        /**
         * TTL 清理任务扫描周期（秒）：默认 300（5 分钟）。
         */
        private Integer ttlScanIntervalSeconds = 300;

        /**
         * 租约续租周期系数：interval = leaseTtlMs × 此比例，默认 1/3
         * （一次失败后仍有约 2/3 TTL 余量，不因单次 Redis 抖动立即丢租约）。
         */
        private Double leaseRenewRatio = 1.0 / 3;
    }

    /**
     * 长期记忆配置（M2，design-m2-long-term-memory.md）。
     *
     * <p>ES 与 embedding 地址/密钥缺失即启动失败（fail-fast），不允许静默降级成"无记忆模式"；
     * 运行期的调用失败才走降级（本轮不注入但对话照常）。两种语义严格区分。
     */
    @Data
    public static class Memory {

        /** ES 地址（如 http://127.0.0.1:9200）。 */
        private String esBaseUrl;

        /** ES 索引名（派生索引，可全量重建）。 */
        private String esIndex = "aics-ltm-v1";

        /** Embedding 端点（OpenAI 兼容，需含 /v1），与模型共用代理。 */
        private String embeddingBaseUrl;

        /** Embedding 模型名（如 text-embedding-3-small）。 */
        private String embeddingModel;

        /** 仅允许明确的回环地址使用本机免鉴权协议，禁止向该端点发送模型凭证。 */
        private boolean embeddingLocal;

        /** 允许本机 BGE 协议时禁止代理、用户信息和远程地址。 */
        public boolean localEndpointValid() {
            if (!embeddingLocal) {
                return false;
            }
            java.net.URI uri = java.net.URI.create(embeddingBaseUrl);
            return "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                    && uri.getPort() > 0 && (embeddingProxyHost == null || embeddingProxyHost.isBlank());
        }

        /**
         * Embedding 密钥。
         *
         * <p>与模型密钥同源（同一网关），从 AICS_EMBEDDING_API_KEY 注入；必须排除出 toString。
         */
        @ToString.Exclude
        private String embeddingApiKey;

        /** 向量维度（须与 ES dense_vector dims 一致，默认 1536）。 */
        private Integer embeddingDims = 1536;

        /** 每轮 kNN 召回条数（默认 5）。 */
        private Integer topK = 5;

        /** 写入后异步 embed 的超时（毫秒）。 */
        private Integer embeddingTimeoutMs = 5000;

        /** 补偿任务扫描间隔（毫秒，默认 30s）。 */
        private Integer compensationIntervalMs = 30_000;

        /** 补偿单次批量上限（默认 100）。 */
        private Integer compensationBatchSize = 100;

        /** 单个条目补偿最大重试次数，超限保持 FAILED 并告警（默认 3）。 */
        private Integer compensationMaxRetries = 3;

        /** Embedding 端点出网代理主机（与主模型一致，境内必需；留空直连）。 */
        private String embeddingProxyHost;

        /** Embedding 端点出网代理端口。 */
        private Integer embeddingProxyPort;

        /** 是否启用长期记忆（默认 true；关闭只影响记忆子系统，不阻断对话）。 */
        private Boolean enabled = Boolean.TRUE;

        /**
         * 跨会话摘要注入开关（2026-12-12，默认 true）。关闭时新会话不注入历史摘要，
         * 不影响 M2 每轮条目召回——两者是独立的注入通道。
         */
        private Boolean summaryInjectionEnabled = Boolean.TRUE;

        /**
         * 跨会话摘要注入条数上限（默认 3）：取当前用户最近 N 份 DISTILL_DONE 摘要。
         * 有界防一次注入撑爆模型输入。
         */
        private Integer summaryInjectionLimit = 3;

        /**
         * 摘要注入去重键 TTL（秒，默认 3600）：同会话首轮 SET NX，TTL 内后续轮次不重复注入。
         * 取 1 小时覆盖典型会话时长；到期后同会话可再注入一次，摘要内容稳定无副作用。
         */
        private Long summaryInjectionDedupTtlSeconds = 3_600L;

        /**
         * 相关性分数门槛（V12，codex P1-4）：kNN 返回的 score 低于本值时不注入。
         *
         * <p>默认 0（不过滤）——ES cosine score 需在实际样本上校准后再调高，
         * 贸然设阈值会把所有记忆挡掉。诊断 trace 记录原始分数供校准。
         */
        private Float minScore = 0.0F;

        /** ES 删除重试队列单批上限（V12）。 */
        private Integer esDeleteBatchSize = 100;

        /** ES 删除重试队列扫描间隔（毫秒，V12）。 */
        private Integer esDeleteIntervalMs = 10_000;

        /**
         * 会话级记忆的有效期（毫秒，默认 24h；V12 有效期链路）。
         *
         * <p>对齐 design-context-memory.md §3.2「expires_at（TTL 归档）」：
         * 当记忆被标记为 {@code SESSION_BOUND} 或 {@code scope=SESSION} 且调用方未显式给
         * expiresAt 时，按本值自动赋 TTL；到期后 ES kNN 与 MySQL 回表双重过滤，不再注入。
         * 稳定偏好（GLOBAL/MODEL_INFERRED）不设 TTL，永久有效。
         */
        private Long sessionMemoryTtlMs = 86_400_000L;
    }

    /**
     * 会话蒸馏配置（M3，design-m3-session-distillation.md）。
     *
     * <p>全部有默认值、非 fail-fast 项：蒸馏是异步旁路，关闭开关只跳过旁路任务，
     * 不影响主对话链路。复用 M2 的 ES/embedding 与小模型端点，不新增外部依赖。
     */
    @Data
    public static class Distillation {
        /** 开启灰度时只扫描不早于此编号的会话，避免误关历史会话。 */
        private long minSessionId;
        /** 可选的单一灰度主体，格式租户号:用户号。 */
        private String account = "";

        /** 与调度 SQL 保持一致，供面板解释已开启但不处理的会话。 */
        public boolean includes(long session, Long tenant, String user) {
            return session >= minSessionId && (account.isEmpty() || account.equals(tenant + ":" + user));
        }

        /** 是否启用蒸馏旁路（默认 true）。 */
        private Boolean enabled = Boolean.TRUE;

        /** 会话空闲超时（毫秒）：最后活动时间超过此值视为可关闭，默认 10 分钟。 */
        private Long idleTimeoutMs = 600_000L;

        /** 扫描间隔（毫秒），默认 60 秒。 */
        private Integer scanIntervalMs = 60_000;

        /** 单次扫描批处理上限（有界，防一次拉爆内存），默认 20。 */
        private Integer batchSize = 20;

        /** 蒸馏输入 token 预算（超长截最近 N 轮），默认 8000。 */
        private Integer maxInputTokens = 8_000;

        /** 蒸馏产出的记忆条数上限，默认 3。 */
        private Integer maxMemories = 3;

        /**
         * 蒸馏冲突识别喂给模型的已有记忆条数上限（V12 更正语义，默认 20）。
         *
         * <p>有界防 prompt 撑爆；取该用户最近 ACTIVE 未过期记忆。模型据此判断新事实是否覆盖旧条目，
         * 输出 supersedesId。取不到/关闭更正时用空清单，行为退化为"只新增不更正"，不影响主链。
         */
        private Integer correctionCandidateLimit = 20;

        /** 蒸馏最大重试次数，超限置 DISTILL_FAILED，默认 3。 */
        private Integer maxRetries = 3;

        /** 重试间隔（毫秒，递增）：第 1/2/3 次失败分别等 1s/5s/15s。 */
        private List<Long> retryDelaysMs = List.of(1_000L, 5_000L, 15_000L);

        /**
         * 终态 FAILED 后的长冷却复查间隔（毫秒，默认 1 小时）。
         *
         * <p>快速重试 3 次仍失败后置 DISTILL_FAILED，但依赖恢复后必须能在下个窗口续跑
         * （design-m3 §7 E2E 矩阵"恢复端点后下个窗口可续"）。因此 FAILED 不是永久终态：
         * 超过本冷却时间会重新进入扫描，并把 retry_count 清零开启新一轮快速重试。
         */
        private Long failedRecheckIntervalMs = 3_600_000L;
    }

    /**
     * MCP 工具服务配置（R3 升级为多 server 列表，design.md §11）。
     *
     * <p>启动时对每个 client 做握手 + {@code tools/list}，用返回的 name / description /
     * inputSchema 注册 Function Calling 定义；代码里不维护任何工具名清单或映射（CONSTITUTION §2）。
     *
     * <p>兼容读取：R1 的单数形态（ai.cs.mcp.base-url/timeout-ms/caller-secret/endpoint）
     * 继续有效——clients 列表为空时由 {@link #effectiveClients()} 归一化为单元素列表，
     * 既有部署零配置迁移。任一 client 在有限重试后仍不可达则启动失败。
     */
    @Data
    public static class Mcp {

        /** 包含首次握手，设为 1 可关闭启动重试。 */
        private int startupMaxAttempts = 4;

        /** 启动失败后的第一次等待时长，随后逐次翻倍，不影响业务工具调用。 */
        private int startupBackoffMs = 1_000;

        /**
         * 多 server 列表（R3，D-R3-1）：每个元素是一个独立 MCP server 连接。
         * 主 Agent 按各领域的 client 核实受信来源，
         * 工具集从所绑 server 的 tools/list 动态全量注册——工具名不出现在任何配置里。
         */
        private List<Client> clients = new java.util.ArrayList<>();

        /**
         * 兼容字段：R1 单 server 形态。clients 非空时忽略；两者都为空视为配置缺失
         * （StartupConfigValidator fail-fast）。保留原字段而非删除，避免 R1 部署升级即破坏。
         */
        private String baseUrl;

        /** 单次工具调用超时（毫秒），兼容字段，clients 形态下用各 client 自己的 timeout-ms。 */
        private Integer timeoutMs;

        /**
         * 调用方身份令牌签名密钥（安全红线，tasks 6.4）：HMAC-SHA256(userId, secret)，
         * 由平台在「模型 → MCP」调用边界注入 callerToken 并覆盖模型填写的任何值；
         * MCP server 端校验签名并把数据归属过滤放进 SQL，形成双端防御。
         * 兼容字段；clients 形态下用各 client 自己的 caller-secret。
         */
        @ToString.Exclude
        private String callerSecret;

        /**
         * MCP 协议端点路径（可空，兼容字段）：base-url 通常已含 /mcp 路径；仅当 base-url
         * 只给根地址时用它补全。McpToolkitConfig 负责去重斜杠拼接。
         */
        private String endpoint;

        /**
         * 归一化出生效的 client 列表：clients 非空优先；否则由 R1 单数字段合成一个
         * id=main-mcp 的元素。两种配置形态最终收敛到同一数据结构，消费方不感知兼容逻辑。
         *
         * @return 生效的 MCP client 列表（不小于 1 个，空列表由启动校验拦截）
         */
        public List<Client> effectiveClients() {
            if (clients != null && !clients.isEmpty()) {
                return clients;
            }
            Client legacy = new Client();
            legacy.setId("main-mcp");
            legacy.setBaseUrl(baseUrl);
            legacy.setTimeoutMs(timeoutMs);
            legacy.setCallerSecret(callerSecret);
            legacy.setEndpoint(endpoint);
            List<Client> single = new java.util.ArrayList<>(1);
            single.add(legacy);
            return single;
        }

        /**
         * 单个 MCP server 连接配置（R3 多 server 形态）。
         *
         * <p>id 是领域绑定与日志定位的锚点，必须全局唯一；工具清单不属于本配置——
         * server 的工具增减由 tools/list 动态反映，与平台配置解耦（D-R3-1 红线）。
         */
        @Data
        public static class Client {

            /** 客户端标识，同时用于领域绑定及模型工具名前缀，所有实例应保持一致。 */
            private String id;

            /** @return SDK 注册和领域排除共用的前缀，单端点也保留，扩容时已注册工具无需改名 */
            public String toolPrefix() {
                return id + "__";
            }

            /** MCP server 地址，例如 {@code http://127.0.0.1:8081/mcp}。不可达则启动失败。 */
            private String baseUrl;

            /** 单次工具调用超时（毫秒）。超时以「工具失败结果」回喂模型，不中断整轮。 */
            private Integer timeoutMs = 15_000;

            /** 调用方身份令牌签名密钥（与该 server 的 CALLER_SECRET 严格一致）。 */
            @ToString.Exclude
            private String callerSecret;

            /** MCP 协议端点路径（可空）：base-url 只给根地址时补全 /mcp。 */
            private String endpoint;
        }
    }

    /**
     * 输入守卫配置（tasks §5）。
     *
     * <p>规则是运营资产：全部来自本配置，代码不内置规则集（GuardRuleEngine 构造期预编译，
     * 编译失败即启动失败）。enabled=false 仅限本地调试直通；enabled=true 时规则表为空
     * 也视为非法配置（StartupConfigValidator 校验），不允许"开着守卫但全放行"。
     */
    @Data
    public static class Guard {

        /** 守卫总开关。false 时输入直通主模型（本地调试用），生产必须 true。 */
        private Boolean enabled;

        /** 参与规则匹配的最大输入长度：防 ReDoS 与失控正则成本；截断只影响判定，不影响放行内容。 */
        private Integer maxInputChars;

        /**
         * 头尾双窗的尾部窗口长度（守卫增强，design §6.2）：判定文本 = 头 max-input-chars
         * + 省略标记 + 尾 tail-chars。堵「前面正常内容 + 尾部藏指令」逃逸——只看头部时
         * 尾部注入永远判定不到。净化（clean）路径不受影响仍全量。
         */
        private Integer judgeTailChars;

        /**
         * 多轮复核窗口轮数（D-GM-4 拍板，默认 3）：仅 SUSPICIOUS 触发复核时，
         * 取当前会话最近 N 轮用户消息摘要（每轮截 200 字）拼进复核上下文，
         * 让「第一轮立人设、第二轮兑现」的渐进攻击在第二轮就被判 ATTACK。
         * 只读无状态：复核请求组装是纯函数，多实例语义不变。
         */
        private Integer reviewContextTurns;

        /** 词库版本轮询兜底间隔（毫秒，默认 60s）：Redis 广播丢失场景的收敛路径（design §8）。 */
        private Long wordRefreshPollMs;

        /** 拦截时向用户推送的安全话术（落 turn.answer，轮次按 SUCCEEDED 终态收口，D-G-1）。 */
        private String blockText;

        /** 规则列表（运营资产）：id + action(BLOCK/SUSPICIOUS) + 正则 + 描述。 */
        private List<RuleDef> rules = new java.util.ArrayList<>();

        /**
         * 输出侧规则列表（守卫增强 D-GM-3）：只在输出复检（decideOutput）时评估，
         * 与输入规则分离——输入侧不该因「答复含系统提示词锚点」被拦。
         * 典型规则：output-exfil（answer 含系统提示词自查锚点 → 替换安全话术）。
         */
        private List<RuleDef> outputRules = new java.util.ArrayList<>();

        /**
         * 外部商用审核 API 的 SPI 配置（守卫增强，design §6.5）。
         *
         * <p>默认 false：不实现不启用（凭证未到位前接口不进链路，也不提供 NoOp 假实现）。
         * enabled=true 而容器无实现 bean → 启动失败（StartupConfigValidator fail-fast），
         * 与「不静默降级」商规一致。
         */
        private ExternalModeration externalModeration = new ExternalModeration();

        /**
         * 外部审核 API 配置段。
         *
         * <p>enabled=false 时 provider/endpoint 可为空（不校验）；true 时二者必填，
         * 且容器必须存在 {@code ModerationClient} 实现 bean，缺一启动失败。
         */
        @Data
        public static class ExternalModeration {

            /** 外部审核开关：默认 false（未接入）；true 时必须有实现 bean + 完整凭证配置。 */
            private Boolean enabled = false;

            /** 供应商标识（如 aliyun-content-safety），启用时必填（SPI 路由依据）。 */
            private String provider;

            /** 审核 API 端点地址，启用时必填（缺失即启动失败，不留占位地址上线）。 */
            private String endpoint;
        }

        /**
         * 单条守卫规则定义。
         *
         * <p>BLOCK：命中即拦截，不进复核；SUSPICIOUS：可疑，进小模型语义复核定夺。
         */
        @Data
        public static class RuleDef {

            /** 规则唯一标识（进诊断节点与拦截原因指标 tag，不可重复）。 */
            private String id;

            /** 处置级别：BLOCK / SUSPICIOUS（拼错启动即失败，不静默忽略）。 */
            private String action;

            /** Java 正则（编译时附加 CASE_INSENSITIVE | UNICODE_CASE）。 */
            private String pattern;

            /** 人类可读描述（诊断与规则调优用）。 */
            private String description;
        }
    }

    /**
     * 企业微信智能机器人配置（长连接模式）。
     *
     * <p>长连接模式不需要公网域名、不需要 AES 加解密、不需要 access_token 体系，凭证只有两项。
     * 但官方规定「同一机器人同一时间只能保持一条有效长连接」，因此必须分布式选主
     * （见 design.md §4.7），多实例各自建连会互相踢抢。
     */
    @Data
    public static class Wecom {

        /** 是否启用渠道。关闭时不建连、不做选主，便于本地只跑 HTTP + SSE 链路。 */
        private Boolean enabled = Boolean.FALSE;

        /** 机器人 BotID。启用渠道时缺失即启动失败。 */
        private String botId;

        /**
         * 机器人 Secret。启用渠道时缺失即启动失败。
         *
         * <p>同 {@link Endpoint#getApiKey()}：必须排除出 toString，防止密钥随日志泄漏。
         */
        @ToString.Exclude
        private String secret;

        /** 长连接地址。 */
        private String wsUrl = "wss://openws.work.weixin.qq.com";

        /** 流式推送节流窗口（毫秒）：渠道限流 30 条/分钟，逐 token 推送会被打爆。 */
        private Integer streamFlushIntervalMs;

        /** 单次推送内容字节上限（UTF-8），超限按字节安全截断。 */
        private Integer maxContentBytes;

        /** 流式回复硬时限（毫秒）：从首次推送起必须在此时间内 finish，否则被服务端结束。 */
        private Integer streamDeadlineMs;

        /**
         * 本 Bot 绑定的租户 ID（tasks 7.4）。启用渠道时缺失即启动失败。
         *
         * <p>R1 单 Bot 单租户：企微渠道收到的所有消息都归属该租户。不做隐式默认租户
         * ——填错租户写出的数据是真实事故，缺失时 fail-fast 比静默回落安全。
         * 多租户多 Bot 的映射扩展（tenant_app 表）留 R2+。
         */
        private Long tenantId;
    }

    /**
     * 轮次取消配置（tasks 2.10）。
     *
     * <p>取消信号走 Redis 标志 + Pub/Sub 双通道：标志供执行方事件循环轮询兜底（防 Pub/Sub 丢消息），
     * 广播供即时唤醒。TTL 与轮询间隔都进配置不硬编码，便于压测时调。
     */
    @Data
    public static class Turn {

        /** 取消标志 TTL（秒）：覆盖最长轮次窗口，到期自清，默认 2h。 */
        private Long cancelFlagTtlSeconds = 7_200L;

        /**
         * 事件循环轮询取消标志的间隔（按事件数）：每 N 个 AgentEvent 查一次 Redis。
         * 默认 1=每个事件都查（delta 密集，取消延迟最低）；压测可调大降低 Redis 读。
         */
        private Integer cancelPollEveryEvents = 1;
    }

    /**
     * token 计量与用户日限额配置（tasks 3.4）。
     *
     * <p>三层账本口径（用户 2026-12-09 拍板）：轮级账本记本轮用量供前端展示与对账；
     * 用户日账本做准入层防滥用（超额整轮拒绝、在途轮次仍答完）；平台级不建 Redis
     * 全局 key，直接对 turn 表四列 SQL 聚合对账。
     *
     * <p>阈值来源：{@link #dailyUserQuota} 是全局默认，Tenant.daily_token_quota 列
     * 非空时按租户覆盖。二者都非 fail-fast——额度是可运营参数，缺省有合理默认值。
     */
    @Data
    public static class Token {

        /**
         * 单用户每日 token 额度（全局默认），按 {@code tenant:userId:yyyyMMdd} 计。
         *
         * <p>采用"已用值判定"：准入时读当天已用，{@code 已用 >= 本值} 则拒绝整轮。
         * 不做预扣，在途轮次允许略微超额但必须完整答完。租户可用
         * {@code tenant.daily_token_quota} 列覆盖本值。
         */
        private Integer dailyUserQuota = 1_000_000;

        /** 轮级账本 TTL（秒）：轮次收口后仍保留一段时间供前端查询，默认 2 小时。 */
        private Long turnLedgerTtlSeconds = 7_200L;

        /** 用户日账本 TTL（秒）：默认 26 小时（跨过次日 0 点 + 2h 缓冲），旧 key 自动清理。 */
        private Long userLedgerTtlSeconds = 93_600L;

        /**
         * replyId 幂等键 TTL（秒）：SDK 重试/重放同一模型调用不二次计数，默认 24 小时。
         * 须大于最长会话时长，避免幂等提前失效导致重复计数。
         */
        private Long replyIdTtlSeconds = 86_400L;

        /**
         * 调用前输入准入（2026-12-12 修复 9）：整包输入的 token 硬上限，超过则 fail-closed
         * 拒绝本轮模型调用。与日额度（累计用量）量纲不同——这里管的是「这一轮要发多少」。
         *
         * <p>计数范围 = system + 会话历史 + 本轮问题 + 工具定义，即 SDK 组装后的
         * {@link io.agentscope.core.middleware.ReasoningInput} 全量。留空（null）时不启用，
         * 保持既有行为，便于灰度；配置前务必留足输出预留（一般 32k 输入上限配 8k 输出预留）。
         */
        private Integer maxInputTokens = null;

        /**
         * 输入超预算时返回给用户的提示（把「输入太长」与「服务不可用」区分开）。
         *
         * <p>超限是用户可修正的输入问题，不该用模型故障的兜底话术误导；前端可据此引导
         * 精简提问或开新会话。留空时回落通用兜底文案。
         */
        private String inputBudgetExceededText = "输入内容过长，请精简提问或开启新会话后重试。";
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
    @Data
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
    }

    /**
     * 知识检索配置（R2）。
     *
     * <p><b>边界（CONSTITUTION §10）</b>：本段只描述「怎么调用 8083」，不描述任何检索算法。
     * 平台<b>不做</b>向量化 / embedding / 建索引 / 分块 / rerank / 知识存储——那些全在 8083
     * 内部。因此本段<b>没有任何存储地址字段</b>，唯一的远端地址是 {@link #baseUrl}。
     * 与 {@link Memory}（M2 长期记忆，自有 ES 索引 {@code aics-ltm-v1}）是两条独立通道，
     * 互不读配置、互不共用客户端。
     *
     * <p><b>总开关语义</b>：{@code enabled=false}（默认）时工具不注册，Agent 工具集与本变更
     * 前逐字节一致（灰度回退）；{@code true} 时 {@link StartupConfigValidator} 强制校验凭证与
     * 数值项，缺失即启动失败（fail-fast）。
     *
     * <p><b>取值单一来源</b>：{@link #topK} 与 {@link #budget} 是 8083 请求体的唯一取值来源，
     * 客户端方法签名不接收这两个参数、工具 schema 也不暴露给模型（design §2 D-R2-4，用户拍板）。
     */
    @Data
    public static class Knowledge {

        /**
         * 总开关。false = 工具不注册，行为与 R2 前逐字节一致（默认，灰度安全）；
         * true = 主 Agent 注册 {@code search_knowledge}。
         */
        private Boolean enabled = Boolean.FALSE;

        /** 8083 知识库服务地址（如 http://127.0.0.1:8083）。平台唯一的知识来源。 */
        private String baseUrl;

        /**
         * 调用方标识（对应 8083 {@code kb_client.client_key}，本变更复用 {@code cs-client}）。
         *
         * <p>非密钥，但与 {@link #clientSecret} 成对使用；仍排除出 toString 以免排障日志里
         * 出现「半个凭证」。
         */
        @ToString.Exclude
        private String clientKey;

        /**
         * 调用方密钥（对应 8083 {@code kb_client.client_secret}，本变更复用 8080 工程同一份）。
         *
         * <p>{@code @ToString.Exclude} 必须保留：本类由 {@code @Data} 生成 toString，
         * 不排除会让密钥随配置对象打印进日志（CONSTITUTION §3 禁止密钥入日志）。
         */
        @ToString.Exclude
        private String clientSecret;

        /**
         * 召回条数，恒由本配置决定（模型与工具层都改不了）。
         *
         * <p>8083 侧夹取到 {@code [1,10]}（实测传 99 返回 10）。默认 5。
         */
        private Integer topK = 5;

        /**
         * 证据块总字符预算，恒由本配置决定。
         *
         * <p>8083 侧夹取到 {@code [200,20000]}（实测传 99999 返回 20000），默认值 4000。
         * <b>不能设太小</b>：8083 的 {@code MIN_BLOCK_CHARS=100} 决定预算不足以容纳一个完整块
         * （header + 100 字符正文）时该块被<b>丢弃而非截断</b>，会导致本该召回的证据凭空消失。
         */
        private Integer budget = 4000;

        /**
         * 单次检索超时（毫秒）。默认 8000。
         *
         * <p><b>为什么不是 3000</b>（2026-12-31 实测取证）：同一 query 连续 8 次检索，
         * 热态耗时 394~433ms，但<b>冷启动首调 4791ms</b>（8083 侧 ES/模型首次加载）。
         * 3000 的默认值会在冷启动时必然超时——而那一调正好是最需要知识的第一问，
         * 打掉等于「首问必无依据」，且模型会把超时当成「检索不可用」如实告知，
         * 表现为「每次重启后第一问都答不上政策」。
         *
         * <p>总等待时间还需计入重试与退避。
         */
        private Integer timeoutMs = 8000;

        /** 单次检索最大尝试次数（含首次）。仅对暂时性故障重试；401/4100/429 不重试。 */
        private Integer maxAttempts = 2;

        /**
         * 每租户每分钟检索次数上限（Redis 共享计数，多实例合并生效）。
         *
         * <p>与 8083 侧 {@code cs-client} 的 {@code qps=100} 是两层不同粒度的保护：
         * 本项防单租户打满共享配额，不影响其他租户。
         */
        private Integer maxPerMinute = 60;

        /** 每租户并发检索上限（Redis 共享计数）。防慢查询堆积拖垮轮次线程。 */
        private Integer maxConcurrent = 8;

        /**
         * 知识空间 id（8083 的 {@code kb} 参数）。
         *
         * <p>留空（默认 null）表示不传该字段，由 8083 按调用方租户可见范围全量检索。
         * <b>不暴露给模型</b>：模型不知道空间 id、也不允许选空间（spec Req 6）。
         */
        private String kb;
    }
}
