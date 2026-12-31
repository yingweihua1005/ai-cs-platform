package com.ai.config;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/**
 * 每个应用副本独立测量到共享依赖的连通性，仅用于观测，不缓存鉴权或业务决策。
 * 独立线程避免抓取请求等待故障依赖，也避免阻塞租约与到期补偿任务。
 * @author ai-cs-platform
 */
@Slf4j
@Component
public final class DiagnosticDependencyMonitor {
    private static final int TIMEOUT_MS = 2000;
    private static final int PERIOD_SECONDS = 5;
    private final HealthEndpoint health;
    private final DiagnosticSettings settings;
    private final KafkaAdmin kafka;
    private Admin client;
    private final java.util.concurrent.ScheduledExecutorService timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("diagnostic-dependency").factory());
    private final AtomicLong database;
    private final AtomicLong cache;
    private final AtomicLong broker;
    private final AtomicLong last;

    /**
     * 注册受控标签。-1 表示启动后尚未取得样本，0 为故障，1 为可用。
     * @param health 与就绪探针共用的真实健康检查
     * @param kafka 平台 Kafka 管理连接配置
     * @param settings 进程级开关
     * @param registry 既有指标注册器
     */
    public DiagnosticDependencyMonitor(HealthEndpoint health, KafkaAdmin kafka, DiagnosticSettings settings,
                                       MeterRegistry registry) {
        this.health = health;
        this.settings = settings;
        this.kafka = kafka;
        database = gauge(registry, "mysql");
        cache = gauge(registry, "redis");
        broker = gauge(registry, "kafka");
        last = registry.gauge("aics.diagnostic.probe.timestamp", new AtomicLong());
        Gauge.builder("aics.diagnostic.enabled", settings, s -> s.isEnabled() ? 1 : 0).register(registry);
        Gauge.builder("aics.diagnostic.capture", settings, s -> s.isCapture() ? 1 : 0).register(registry);
        Gauge.builder("aics.diagnostic.readable", settings, s -> s.isReadable() ? 1 : 0).register(registry);
    }

    /** 注册每项依赖的最后一次实测结果，名称不能来自请求。 */
    private static AtomicLong gauge(MeterRegistry registry, String name) {
        AtomicLong value = new AtomicLong(-1);
        Gauge.builder("aics.diagnostic.dependency.up", value, AtomicLong::get)
                .tag("dependency", name).register(registry);
        return value;
    }

    /** 应用就绪后才观察，Kafka 故障不会切断不依赖分发的 Web 聊天。 */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (settings.isEnabled()) {
            var config = new HashMap<>(kafka.getConfigurationProperties());
            config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, TIMEOUT_MS);
            config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, TIMEOUT_MS);
            client = Admin.create(config);
            timer.scheduleWithFixedDelay(this::sample, 0, PERIOD_SECONDS, TimeUnit.SECONDS);
        }
    }

    /** 单项失败不能阻止其他依赖采样。 */
    private void sample() {
        database.set(check("db"));
        cache.set(check("redis"));
        try {
            broker.set(client.describeCluster().nodes().get(TIMEOUT_MS, TimeUnit.MILLISECONDS).isEmpty() ? 0 : 1);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception unavailable) {
            if (broker.getAndSet(0) != 0) {
                log.warn("Kafka 元数据查询失败 type={}", unavailable.getClass().getSimpleName());
            }
        }
        last.set(java.time.Instant.now().getEpochSecond());
    }

    /** 仅使用探针状态，不采集地址、异常明细及访问凭证。 */
    private long check(String id) {
        try {
            var component = health.healthForPath(id);
            return component != null && Status.UP.equals(component.getStatus()) ? 1 : 0;
        } catch (RuntimeException unavailable) {
            log.warn("健康检查不可用 dependency={} type={}", id, unavailable.getClass().getSimpleName());
            return 0;
        }
    }

    /** 先停止采样，再关闭本组件专有的 Kafka 客户端。 */
    @PreDestroy
    public void stop() {
        timer.shutdownNow();
        if (client != null) {
            client.close(Duration.ofMillis(TIMEOUT_MS));
        }
    }
}
