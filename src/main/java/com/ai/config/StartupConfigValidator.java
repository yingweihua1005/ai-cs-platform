package com.ai.config;

import com.ai.memory.EmbeddingClient;
import com.ai.memory.EsLtmStore;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 启动期配置校验器：关键配置缺失即启动失败（fail-fast）。
 *
 * <p>为什么必须有这一层（CONSTITUTION §3）：商用系统最危险的不是「启动失败」，而是
 * 「缺了关键依赖还照常启动，然后在运行期悄悄降级」——比如没有模型密钥却启动成功，
 * 用户提问时才报错；或者 MCP 不可达却以「无工具」模式运行，模型会开始编造业务数据。
 * 这类静默降级在测试环境看不出来，上线后表现为随机故障与数据幻觉。
 *
 * <p>校验时机：本类实现 {@link InitializingBean}，在所有单例 Bean 初始化完成后、容器对外
 * 提供服务之前执行。抛出异常会让 Spring 上下文启动失败，进程退出，K8s 探针不会把流量放进来。
 *
 * <p>安全约束：校验失败时**只打印配置项名称，不打印配置值**，避免密钥进入日志。
 *
 * <p>校验范围只覆盖「缺失即不可用」的配置。可达性（模型、MCP、企微连接）由各自组件在
 * 启动期做真实探测，不在本类里做网络调用——避免启动被外部抖动拖慢或误杀。
 *
 * <p>依赖注入用 {@code @RequiredArgsConstructor}：等价于手写「final 字段 + 构造器」注入
 * （CONSTITUTION §7.1 禁止字段注入），只是省掉样板代码。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StartupConfigValidator implements InitializingBean {

    /** 默认策略允许少量调整，但限制指数退避，最长累计等待 310 秒（不含网络耗时）。 */
    private static final int MAX_MCP_STARTUP_ATTEMPTS = 6;
    private static final int MAX_MCP_BACKOFF_MS = 10_000;
    /** 当前模型函数名最多 64 字符，除去双下划线和至少一位远端名称。 */
    private static final java.util.regex.Pattern MCP_CLIENT_ID =
            java.util.regex.Pattern.compile("[a-zA-Z0-9_-]{1,61}");

    /**
     * 8083 侧 topK 夹取上限（实测传 99 返回 10）。配超过它只是被静默夹取，
     * 会造成「配置值 ≠ 实际生效值」的排障陷阱，因此启动期显式拒绝。
     */
    private static final int KB_TOP_K_MAX = 10;

    /**
     * 8083 侧 budget 夹取下限（实测夹取到 [200,20000]）。低于它会因 8083 的
     * {@code MIN_BLOCK_CHARS=100} 加上块头部而丢弃全部证据块——配了等于没配。
     */
    private static final int KB_BUDGET_MIN = 200;

    /** 平台类型化配置。 */
    private final AiCsProperties properties;

    /** Spring 环境，用于校验 spring.* 下的基础设施配置。 */
    private final Environment environment;

    /** Embedding 客户端（M2）：启用时做真实探活，不可达即启动失败。 */
    private final EmbeddingClient embeddingClient;

    /** ES 派生索引（M2）：启用时做 ping + 幂等 bootstrap。 */
    private final EsLtmStore esLtmStore;

    /** 8083 知识检索客户端（R2）：启用时做真实探活，不可达或凭证错误即启动失败。 */
    private final com.ai.knowledge.KnowledgeClient knowledgeClient;

    /**
     * 外部审核 SPI 的延迟查找（守卫增强 §6.5）：enabled=true 时容器必须存在实现 bean。
     * 用 ObjectProvider 而非直接注入——默认无实现 bean，直接注入会启动失败，本字段使命
     * 恰恰是「判定实现是否存在」。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.ai.guard.ModerationClient>
            moderationClientProvider;

    /**
     * 容器初始化完成后执行校验；收集全部缺失项一次性报出，而不是遇到第一个就退出。
     *
     * <p>一次性报出的原因：运维排障时希望一次看到所有缺什么，而不是改一个启动一次、
     * 反复重启七八次。
     *
     * @throws IllegalStateException 存在缺失或非法配置时抛出，导致启动失败
     */
    @Override
    @SuppressWarnings("PMD.MethodTooLongRule")
    public void afterPropertiesSet() {
        List<String> missing = new ArrayList<>();

        // ---- 模型网关：主/小模型都必须完整 ----
        validateEndpoint(properties.getModel().getPrimary(), "ai.cs.model.primary", missing);
        validateEndpoint(properties.getModel().getSmall(), "ai.cs.model.small", missing);
        // 降级接管预算（tasks 3.2/3.3 拍板 D3）：fallback 小模型替答的单次超时与重试
        requirePositive(properties.getModel().getFallbackTimeoutMs(),
                "ai.cs.model.fallback-timeout-ms", missing);
        if (properties.getModel().getFallbackMaxRetries() == null
                || properties.getModel().getFallbackMaxRetries() < 0) {
            missing.add("ai.cs.model.fallback-max-retries（需为 >= 0 的整数）");
        }

        // ---- MCP：工具能力的事实源，缺失即不可用（R3 升级多 server 校验）----
        // 两形态收敛：clients 列表优先；空则回退 R1 单数形态，都缺即 fail-fast。
        AiCsProperties.Mcp mcp = properties.getMcp();
        // 限制指数退避的最大总等待时间，防止误配让启动无限期滞留。
        if (mcp.getStartupMaxAttempts() < 1 || mcp.getStartupMaxAttempts() > MAX_MCP_STARTUP_ATTEMPTS) {
            missing.add("ai.cs.mcp.startup-max-attempts（含首次，范围 1～6）");
        }
        if (mcp.getStartupBackoffMs() < 1 || mcp.getStartupBackoffMs() > MAX_MCP_BACKOFF_MS) {
            missing.add("ai.cs.mcp.startup-backoff-ms（范围 1～10000）");
        }
        List<AiCsProperties.Mcp.Client> mcpClients = mcp.effectiveClients();
        for (int i = 0; i < mcpClients.size(); i++) {
            AiCsProperties.Mcp.Client client = mcpClients.get(i);
            String prefix = "ai.cs.mcp.clients[" + i + "]";
            if (client.getId() == null || !MCP_CLIENT_ID.matcher(client.getId()).matches()) {
                missing.add(prefix + ".id（限 1～61 位英文字母、数字、下划线或连字符）");
            }
            requireText(client.getBaseUrl(), prefix + ".base-url", missing);
            requirePositive(client.getTimeoutMs(), prefix + ".timeout-ms", missing);
            // 身份令牌签名密钥是安全红线（tasks 6.4）：不配密钥则「身份注入」退化为摆设，
            // MCP server 端一律验签失败——表现为「所有订单都查不到」的静默失效，必须 fail-fast。
            requireText(client.getCallerSecret(), prefix + ".caller-secret", missing);
        }
        // client id 全局唯一性：领域绑定按 id 寻址，重复 id 会导致注册错乱。
        long distinctIds = mcpClients.stream()
                .map(AiCsProperties.Mcp.Client::getId).distinct().count();
        if (distinctIds != mcpClients.size()) {
            missing.add("ai.cs.mcp.clients[].id（存在重复 id，必须全局唯一）");
        }

        // ---- 多智能体编排（R3）：启用时领域映射与意图规则必须合法 ----
        // 允许「关闭时不配」的灰度形态；开启后按 D-R3-1 红线校验（不出现工具名）。
        validateMultiAgent(missing);

        // ---- 长期记忆（M2）：启用时 ES/embedding 配置必须齐全 ----
        // 关键：不允许「配了 enabled=true 但缺地址/密钥」却静默以无记忆模式启动；
        // 关掉 enabled 则是显式选择，用于压测隔离记忆子系统。
        if (Boolean.TRUE.equals(properties.getMemory().getEnabled())) {
            AiCsProperties.Memory memory = properties.getMemory();
            requireText(memory.getEsBaseUrl(), "ai.cs.memory.es-base-url", missing);
            requireText(memory.getEsIndex(), "ai.cs.memory.es-index", missing);
            requireText(memory.getEmbeddingBaseUrl(), "ai.cs.memory.embedding-base-url", missing);
            requireText(memory.getEmbeddingModel(), "ai.cs.memory.embedding-model", missing);
            requireText(memory.getEmbeddingApiKey(), "ai.cs.memory.embedding-api-key", missing);
            requirePositive(memory.getEmbeddingDims(), "ai.cs.memory.embedding-dims", missing);
            requirePositive(memory.getTopK(), "ai.cs.memory.top-k", missing);
            requirePositive(memory.getEmbeddingTimeoutMs(), "ai.cs.memory.embedding-timeout-ms", missing);
        }

        // ---- 知识检索（R2）：启用时凭证与数值项必须齐全 ----
        // 与 M2 同款语义：不允许「配了 enabled=true 但缺地址/凭证」却静默以「无知识」模式启动——
        // 那会让模型在没有 search_knowledge 的情况下按知识段提示词去回答政策问题，直接变成编造。
        // 关掉 enabled 是显式的灰度回退选择（行为与 R2 前逐字节一致），不校验。
        validateKnowledge(missing);

        // ---- 企微渠道：仅在启用时要求凭证，避免未接入渠道的环境无法启动 ----
        if (Boolean.TRUE.equals(properties.getWecom().getEnabled())) {
            requireText(properties.getWecom().getBotId(), "ai.cs.wecom.bot-id", missing);
            requireText(properties.getWecom().getSecret(), "ai.cs.wecom.secret", missing);
            // 租户 ID（tasks 7.4）：渠道消息全部归属该租户；缺失无法定位身份归属，拒绝启动。
            // 只查非 null 不查存在性——Long 型由绑定器负责解析，0/负数视为非法值同样拒绝
            Long wecomTenantId = properties.getWecom().getTenantId();
            if (wecomTenantId == null || wecomTenantId <= 0) {
                missing.add("ai.cs.wecom.tenant-id（缺失或非法，须为正整数）");
            }
        }

        // ---- 基础设施：数据源 / Redis / Kafka ----
        requireProperty("spring.datasource.url", missing);
        requireProperty("spring.data.redis.host", missing);
        requireProperty("spring.kafka.bootstrap-servers", missing);

        // ---- 容量：必须为正数，否则线程池/队列会退化成无界或非法值 ----
        validateCapacity(missing);

        // ---- token 计量（tasks 3.4）：额度与 TTL 必须为正，否则拒绝所有用户或键永不过期 ----
        validateToken(missing);

        // ---- 输入守卫（tasks §5）：enabled=true 时规则表必须非空、每条可编译、字段合法 ----
        // 不允许「开着守卫但零规则」的假就绪——那等于全部放行，是注入裸奔
        validateGuard(missing);

        if (!missing.isEmpty()) {
            // 只打键名不打值：值里可能有密钥
            log.error("启动失败：以下关键配置缺失或非法（共 {} 项）：{}", missing.size(), missing);
            throw new IllegalStateException(
                    "关键配置缺失或非法，拒绝启动（fail-fast）：" + String.join(", ", missing));
        }

        // 主模型端点通常需要出网代理；这里只提示，不阻断——是否需要代理取决于部署网络，
        // 真正不可达会在启动期可达性探测与首次调用时暴露。
        AiCsProperties.Endpoint primary = properties.getModel().getPrimary();
        if (isBlank(primary.getProxyHost())) {
            log.warn("主模型未配置出网代理（ai.cs.model.primary.proxy-host 为空）。"
                    + "若部署网络无法直连 {}，调用会失败。", primary.getBaseUrl());
        }

        // ---- 长期记忆（M2）真实探活：ES ping + 索引 bootstrap + embedding 端点调用 ----
        // 配置齐全但服务不可达也必须在启动期暴露，不能等到用户提问时才静默降级。
        if (Boolean.TRUE.equals(properties.getMemory().getEnabled())) {
            esLtmStore.probeAndBootstrap();
            embeddingClient.probe();
            log.info("长期记忆依赖探活通过：ES 索引 {} + embedding {}",
                    properties.getMemory().getEsIndex(), properties.getMemory().getEmbeddingModel());
        }

        // ---- 知识检索（R2）真实探活：配置齐全但 8083 不可达/凭证错误也必须启动期暴露 ----
        // 探活走无检索副作用的 related-cases 端点（同样过 ApiKeyFilter 验凭证）。
        // 放在 missing 校验之后：配置本身就不合法时不必再打一次网络请求。
        if (Boolean.TRUE.equals(properties.getKnowledge().getEnabled())) {
            knowledgeClient.probe();
            log.info("知识检索依赖探活通过：8083 {}（clientKey={}，凭证不打印）",
                    properties.getKnowledge().getBaseUrl(),
                    properties.getKnowledge().getClientKey());
        }

        log.info("启动配置校验通过：模型主/小档、MCP、基础设施、容量参数均已就绪；"
                        + "长期记忆 enabled={}（embDims={}/topK={}），知识检索 enabled={}，企微渠道 enabled={}",
                properties.getMemory().getEnabled(), properties.getMemory().getEmbeddingDims(),
                properties.getMemory().getTopK(), properties.getKnowledge().getEnabled(),
                properties.getWecom().getEnabled());
    }

    /**
     * 校验知识检索配置（R2）。
     *
     * <p>{@code enabled=false} 时整体跳过：这是显式的灰度回退选择，行为必须与 R2 前逐字节一致，
     * 不应因为「没配 8083 地址」而启动失败。
     *
     * <p>{@code enabled=true} 时分两类校验：
     * <ul>
     *   <li><b>缺失即不可用</b>：{@code base-url} / {@code client-key} / {@code client-secret}
     *       必须非空白——缺凭证时 8083 一律 401，表现为「全平台无知识」且模型会开始编造政策；</li>
     *   <li><b>有默认值但配错就出事</b>：{@code top-k} / {@code budget} / {@code timeout-ms} /
     *       {@code max-attempts} / {@code max-per-minute} / {@code max-concurrent} 必须为正整数。
     *       尤其 {@code budget}：8083 的 {@code MIN_BLOCK_CHARS=100} 决定预算不足以容纳一个完整块时
     *       该块被<b>丢弃而非截断</b>，配成极小值会让本该召回的证据凭空消失。</li>
     * </ul>
     *
     * <p>只打键名不打值：{@code client-secret} 是密钥，{@code base-url} 可能含内网拓扑信息。
     *
     * @param missing 缺失项收集器
     */
    private void validateKnowledge(List<String> missing) {
        AiCsProperties.Knowledge knowledge = properties.getKnowledge();
        if (knowledge == null || !Boolean.TRUE.equals(knowledge.getEnabled())) {
            return;
        }
        requireText(knowledge.getBaseUrl(), "ai.cs.knowledge.base-url", missing);
        requireText(knowledge.getClientKey(), "ai.cs.knowledge.client-key", missing);
        requireText(knowledge.getClientSecret(), "ai.cs.knowledge.client-secret", missing);
        requirePositive(knowledge.getTopK(), "ai.cs.knowledge.top-k", missing);
        requirePositive(knowledge.getBudget(), "ai.cs.knowledge.budget", missing);
        requirePositive(knowledge.getTimeoutMs(), "ai.cs.knowledge.timeout-ms", missing);
        requirePositive(knowledge.getMaxAttempts(), "ai.cs.knowledge.max-attempts", missing);
        requirePositive(knowledge.getMaxPerMinute(), "ai.cs.knowledge.max-per-minute", missing);
        requirePositive(knowledge.getMaxConcurrent(), "ai.cs.knowledge.max-concurrent", missing);
        // 召回条数上限：8083 侧夹取到 [1,10]，配超过 10 只是被静默夹取，
        // 但会让「配置值 ≠ 实际生效值」这类排障陷阱出现——显式拒绝而不是悄悄生效。
        if (knowledge.getTopK() != null && knowledge.getTopK() > KB_TOP_K_MAX) {
            missing.add("ai.cs.knowledge.top-k（8083 侧夹取到 [1," + KB_TOP_K_MAX
                    + "]，超过 " + KB_TOP_K_MAX + " 不会生效）");
        }
        // 预算下限：8083 的 MIN_BLOCK_CHARS=100 加上块头部，低于 200 必然丢弃全部块
        if (knowledge.getBudget() != null && knowledge.getBudget() < KB_BUDGET_MIN) {
            missing.add("ai.cs.knowledge.budget（8083 侧夹取到 [" + KB_BUDGET_MIN
                    + ",20000]，低于 " + KB_BUDGET_MIN + " 会丢弃全部证据块）");
        }
    }

    /**
     * 校验多智能体编排配置（R3）。
     *
     * <p>multi-agent.enabled=false：跳过校验（灰度安全默认；域名/意图不配也不阻断启动，
     * 因为整层未启用）。true 时：意图规则表非空（开着路由却无规则=全走 GENERAL，
     * 等于没有路由）；每个领域 id 唯一、tags 非空、mcp-clients 非空且必须指向
     * 真实存在的 client id（绑定错 server = 路由到空工具集，fail-fast）。
     *
     * <p>D-R3-1 红线：exclude-tools 之外不允许任何工具名进配置；exclude 引用了
     * tools/list 中不存在的工具名属配置过期（运行期 WARN，不阻断启动——server 有权
     * 单边增删工具）。
     *
     * @param missing 缺失项收集器
     */
    private void validateMultiAgent(List<String> missing) {
        AiCsProperties.Agent agent = properties.getAgent();
        if (!Boolean.TRUE.equals(agent.getMultiAgent().getEnabled())) {
            return;
        }
        AiCsProperties.Agent.MultiAgent multi = agent.getMultiAgent();
        requirePositive(multi.getMaxSubtasks(), "ai.cs.agent.multi-agent.max-subtasks", missing);
        requirePositive(multi.getSubtaskTimeoutSeconds(),
                "ai.cs.agent.multi-agent.subtask-timeout-seconds", missing);
        requirePositive(agent.getIntent().getContextResolveTimeoutMs(),
                "ai.cs.agent.intent.context-resolve-timeout-ms", missing);
        // 意图规则表：开着路由必须给规则，零规则=全部 GENERAL 的假路由
        if (agent.getIntent().getRules() == null || agent.getIntent().getRules().isEmpty()) {
            missing.add("ai.cs.agent.intent.rules（multi-agent.enabled=true 时至少一条）");
        } else {
            for (int i = 0; i < agent.getIntent().getRules().size(); i++) {
                AiCsProperties.Agent.KeywordRule rule = agent.getIntent().getRules().get(i);
                String prefix = "ai.cs.agent.intent.rules[" + i + "]";
                requireText(rule.getTag(), prefix + ".tag", missing);
                if (rule.getKeywords() == null || rule.getKeywords().isEmpty()) {
                    missing.add(prefix + ".keywords（至少一个关键词）");
                }
            }
        }
        // 领域映射：id 唯一、tags 非空、mcp-clients 指向真实 client
        List<String> clientIds = properties.getMcp().effectiveClients().stream()
                .map(AiCsProperties.Mcp.Client::getId).toList();
        java.util.Set<String> domainIds = new java.util.HashSet<>();
        for (int i = 0; i < agent.getDomains().size(); i++) {
            AiCsProperties.Agent.Domain domain = agent.getDomains().get(i);
            String prefix = "ai.cs.agent.domains[" + i + "]";
            requireText(domain.getId(), prefix + ".id", missing);
            if (!domainIds.add(domain.getId())) {
                missing.add(prefix + ".id（重复：" + domain.getId() + "）");
            }
            if (domain.getTags() == null || domain.getTags().isEmpty()) {
                missing.add(prefix + ".tags（至少一个意图标签）");
            }
            if (domain.getMcpClients() == null || domain.getMcpClients().isEmpty()) {
                missing.add(prefix + ".mcp-clients（至少绑定一个 MCP client）");
            } else {
                for (String clientId : domain.getMcpClients()) {
                    if (!clientIds.contains(clientId)) {
                        missing.add(prefix + ".mcp-clients（" + clientId
                                + " 不在 ai.cs.mcp.clients 列表中）");
                    }
                }
            }
            if (domain.getMaxIters() == null || domain.getMaxIters() <= 0) {
                missing.add(prefix + ".max-iters（需为正整数）");
            }
        }
    }

    /**
     * 校验单个模型端点配置。
     *
     * @param endpoint 端点配置
     * @param prefix   配置前缀（用于报错定位）
     * @param missing  缺失项收集器
     */
    private void validateEndpoint(AiCsProperties.Endpoint endpoint, String prefix, List<String> missing) {
        if (endpoint == null) {
            missing.add(prefix + ".*");
            return;
        }
        requireText(endpoint.getBaseUrl(), prefix + ".base-url", missing);
        requireText(endpoint.getModelId(), prefix + ".model-id", missing);
        requireText(endpoint.getApiKey(), prefix + ".api-key", missing);
        requirePositive(endpoint.getTimeoutMs(), prefix + ".timeout-ms", missing);
        if (endpoint.getMaxRetries() == null || endpoint.getMaxRetries() < 0) {
            missing.add(prefix + ".max-retries（需为 >= 0 的整数）");
        }
    }

    /**
     * 校验输入守卫配置（tasks §5）。
     *
     * <p>enabled=true 时：block-text / max-input-chars 必须有效；规则表非空；
     * 每条规则 id 非空、action 必须是 BLOCK/SUSPICIOUS、pattern 可编译。
     * enabled=false 为显式关闭（本地调试），不校验规则。
     *
     * @param missing 缺失项收集器
     */
    private void validateGuard(List<String> missing) {
        AiCsProperties.Guard guard = properties.getGuard();
        if (!Boolean.TRUE.equals(guard.getEnabled())) {
            // 显式关闭：打 WARN 留痕（生产关闭守卫是重大配置决策，不应无声通过）
            log.warn("输入守卫已关闭（ai.cs.guard.enabled=false），用户输入将不经判定直通主模型");
            return;
        }
        requireText(guard.getBlockText(), "ai.cs.guard.block-text", missing);
        requirePositive(guard.getMaxInputChars(), "ai.cs.guard.max-input-chars", missing);
        if (guard.getRules() == null || guard.getRules().isEmpty()) {
            missing.add("ai.cs.guard.rules（enabled=true 时至少一条规则）");
            return;
        }
        for (int i = 0; i < guard.getRules().size(); i++) {
            AiCsProperties.Guard.RuleDef def = guard.getRules().get(i);
            String prefix = "ai.cs.guard.rules[" + i + "]";
            requireText(def.getId(), prefix + ".id", missing);
            requireText(def.getPattern(), prefix + ".pattern", missing);
            // action 合法性 + 正则可编译性：在这里先试一遍，把错误信息定位到具体规则
            boolean actionInvalid = def.getAction() == null
                    || (!"BLOCK".equals(def.getAction()) && !"SUSPICIOUS".equals(def.getAction()));
            if (actionInvalid) {
                missing.add(prefix + ".action（须为 BLOCK 或 SUSPICIOUS）");
            }
            if (!isBlank(def.getPattern())) {
                try {
                    java.util.regex.Pattern.compile(def.getPattern());
                } catch (Exception e) {
                    // 只报规则位置与键名，不打印 pattern 内容本身（可能含业务敏感片段）
                    missing.add(prefix + ".pattern（正则编译失败：" + e.getClass().getSimpleName() + "）");
                }
            }
        }
        // 输出侧规则（守卫增强 D-GM-3）：与输入规则同款校验，fail-fast 语义一致
        for (int i = 0; i < guard.getOutputRules().size(); i++) {
            AiCsProperties.Guard.RuleDef def = guard.getOutputRules().get(i);
            String prefix = "ai.cs.guard.output-rules[" + i + "]";
            requireText(def.getId(), prefix + ".id", missing);
            requireText(def.getPattern(), prefix + ".pattern", missing);
            boolean outputActionInvalid = def.getAction() == null
                    || (!"BLOCK".equals(def.getAction()) && !"SUSPICIOUS".equals(def.getAction()));
            if (outputActionInvalid) {
                missing.add(prefix + ".action（须为 BLOCK 或 SUSPICIOUS）");
            }
            if (!isBlank(def.getPattern())) {
                try {
                    java.util.regex.Pattern.compile(def.getPattern());
                } catch (Exception e) {
                    missing.add(prefix + ".pattern（正则编译失败：" + e.getClass().getSimpleName() + "）");
                }
            }
        }
        // 外部审核 SPI（守卫增强 §6.5）：enabled=true 时必须同时具备实现 bean 与完整配置——
        // 缺一启动失败。这是「不静默降级」商规的落点：绝不允许「开关开了却没接通」的假就绪。
        AiCsProperties.Guard.ExternalModeration ext = guard.getExternalModeration();
        if (Boolean.TRUE.equals(ext.getEnabled())) {
            if (moderationClientProvider.getIfAvailable() == null) {
                missing.add("ai.cs.guard.external-moderation.enabled=true 但容器无 ModerationClient "
                        + "实现 bean（凭证到位后按 provider 写真实实现类，不允许 NoOp 假实现）");
            }
            requireText(ext.getProvider(), "ai.cs.guard.external-moderation.provider", missing);
            requireText(ext.getEndpoint(), "ai.cs.guard.external-moderation.endpoint", missing);
        }
    }

    /**
     * 校验容量参数：必须显式配置且为正数。
     *
     * <p>不为正数就意味着「无界」或「非法」，两者在高并发下都会导致雪崩，
     * 因此按缺失处理而不是给默认值兜底。
     *
     * @param missing 缺失项收集器
     */
    private void validateCapacity(List<String> missing) {
        AiCsProperties.Capacity capacity = properties.getCapacity();
        requirePositive(capacity.getTurnExecutorCoreSize(), "ai.cs.capacity.turn-executor-core-size", missing);
        requirePositive(capacity.getTurnExecutorMaxSize(), "ai.cs.capacity.turn-executor-max-size", missing);
        requirePositive(capacity.getTurnExecutorQueueCapacity(), "ai.cs.capacity.turn-executor-queue-capacity", missing);
        requirePositive(capacity.getTenantMaxConcurrentTurns(), "ai.cs.capacity.tenant-max-concurrent-turns", missing);
        requirePositive(capacity.getUserTurnsPerMinute(), "ai.cs.capacity.user-turns-per-minute", missing);
        requirePositive(capacity.getSessionLeaseTtlMs(), "ai.cs.capacity.session-lease-ttl-ms", missing);
        requirePositive(capacity.getSseHeartbeatMs(), "ai.cs.capacity.sse-heartbeat-ms", missing);

        // 核心线程数不能大于最大线程数，否则线程池行为不可预期
        if (capacity.getTurnExecutorCoreSize() != null && capacity.getTurnExecutorMaxSize() != null
                && capacity.getTurnExecutorCoreSize() > capacity.getTurnExecutorMaxSize()) {
            missing.add("ai.cs.capacity.turn-executor-core-size（不能大于 max-size）");
        }
    }

    /**
     * 校验 token 计量配置（tasks 3.4）。
     *
     * <p>这些项都有合理默认值（非"缺失即失败"），但一旦被显式配成 0/负数会造成严重后果：
     * 日额度为 0 → 拒绝所有用户；TTL 为 0 → Redis 键永不过期（内存泄漏）。因此做正值校验，
     * 与容量组同口径 fail-fast。
     *
     * @param missing 缺失项收集器
     */
    private void validateToken(List<String> missing) {
        AiCsProperties.Token token = properties.getToken();
        requirePositive(token.getDailyUserQuota(), "ai.cs.token.daily-user-quota", missing);
        requirePositive(token.getTurnLedgerTtlSeconds(), "ai.cs.token.turn-ledger-ttl-seconds", missing);
        requirePositive(token.getUserLedgerTtlSeconds(), "ai.cs.token.user-ledger-ttl-seconds", missing);
        requirePositive(token.getReplyIdTtlSeconds(), "ai.cs.token.reply-id-ttl-seconds", missing);
    }

    /**
     * 要求配置值非空白。
     *
     * @param value   配置值
     * @param keyName 配置键名（仅用于报错，不打印值）
     * @param missing 缺失项收集器
     */
    private void requireText(String value, String keyName, List<String> missing) {
        if (isBlank(value)) {
            missing.add(keyName);
        }
    }

    /**
     * 要求 Spring 环境中的属性存在且非空白。
     *
     * @param keyName 属性键名
     * @param missing 缺失项收集器
     */
    private void requireProperty(String keyName, List<String> missing) {
        if (isBlank(environment.getProperty(keyName))) {
            missing.add(keyName);
        }
    }

    /**
     * 要求数值配置为正整数。
     *
     * @param value   配置值
     * @param keyName 配置键名
     * @param missing 缺失项收集器
     */
    private void requirePositive(Integer value, String keyName, List<String> missing) {
        if (value == null || value <= 0) {
            missing.add(keyName + "（需为正整数）");
        }
    }

    /** Long 型正值校验重载（token TTL 等长周期配置用，与 Integer 版同语义）。 */
    private void requirePositive(Long value, String keyName, List<String> missing) {
        if (value == null || value <= 0) {
            missing.add(keyName + "（需为正整数）");
        }
    }

    /**
     * 判断字符串是否为空白。
     *
     * @param value 待判断字符串
     * @return true 表示 null 或去除首尾空白后为空
     */
    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
