package com.ai.config;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * @author ai-cs-platform
 */
@Component
public class StartupConfigValidator implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(StartupConfigValidator.class);

    private final AiCsProperties properties;

    private final Environment environment;

    /**
     * 构造器注入（CONSTITUTION §7.1：禁止字段注入）。
     *
     * @param properties 平台类型化配置
     * @param environment Spring 环境，用于校验 spring.* 下的基础设施配置
     */
    public StartupConfigValidator(AiCsProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * 容器初始化完成后执行校验；收集全部缺失项一次性报出，而不是遇到第一个就退出。
     *
     * <p>一次性报出的原因：运维排障时希望一次看到所有缺什么，而不是改一个启动一次、
     * 反复重启七八次。
     *
     * @throws IllegalStateException 存在缺失或非法配置时抛出，导致启动失败
     */
    @Override
    public void afterPropertiesSet() {
        List<String> missing = new ArrayList<>();

        // ---- 模型网关：主/小模型都必须完整 ----
        validateEndpoint(properties.getModel().getPrimary(), "ai.cs.model.primary", missing);
        validateEndpoint(properties.getModel().getSmall(), "ai.cs.model.small", missing);

        // ---- MCP：工具能力的事实源，缺失即不可用 ----
        requireText(properties.getMcp().getBaseUrl(), "ai.cs.mcp.base-url", missing);

        // ---- 企微渠道：仅在启用时要求凭证，避免未接入渠道的环境无法启动 ----
        if (Boolean.TRUE.equals(properties.getWecom().getEnabled())) {
            requireText(properties.getWecom().getBotId(), "ai.cs.wecom.bot-id", missing);
            requireText(properties.getWecom().getSecret(), "ai.cs.wecom.secret", missing);
        }

        // ---- 基础设施：数据源 / Redis / Kafka ----
        requireProperty("spring.datasource.url", missing);
        requireProperty("spring.data.redis.host", missing);
        requireProperty("spring.kafka.bootstrap-servers", missing);

        // ---- 容量：必须为正数，否则线程池/队列会退化成无界或非法值 ----
        validateCapacity(missing);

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

        log.info("启动配置校验通过：模型主/小档、MCP、基础设施、容量参数均已就绪；"
                + "企微渠道 enabled={}", properties.getWecom().getEnabled());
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
