package com.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 应用启动入口。
 *
 * <p>本工程是公司级线上智能客服 Agent 平台，按五次生产发布（R1~R5）逐步演进，
 * 当前为 R1「商用级 Agent 最小闭环」。它不是 demo：所有外部依赖（模型、MCP、MySQL、Redis、Kafka、
 * 企微机器人）都使用真实服务，关键配置缺失时启动即失败（见
 * {@link com.ai.config.StartupConfigValidator}），不做静默降级。
 *
 * <p>启动前置条件：
 * <ul>
 *   <li>JDK 21（默认 JDK 17 会报「不支持发行版本 21」）；</li>
 *   <li>MySQL / Redis / Kafka 可达；</li>
 *   <li>MCP server（8081）可达——工具能力以它的 {@code tools/list} 为唯一事实源，不可达则启动失败；</li>
 *   <li>主模型端点需要出网代理时，在 {@code ai.cs.model.primary.proxy-*} 配置。</li>
 * </ul>
 *
 * <p>多实例语义：本应用是无状态服务，任意实例可处理任意请求；跨请求/跨轮次/跨会话状态一律在
 * MySQL / Redis / Kafka，进程内只保留请求级与单轮级状态且必然清理（CONSTITUTION §4）。
 *
 * <p>类上注解说明：{@code @ConfigurationPropertiesScan} 扫描 com.ai.config 包的类型化
 * 配置类，避免散落 @Value（后期接 Apollo 时无需满工程改造）；{@code @EnableScheduling}
 * 开启定时补偿任务（M2 记忆向量化 PENDING 重试），多实例语义靠 Redis 分布式锁保证单执行。
 *
 * @author ai-cs-platform
 */
@SpringBootApplication
@ConfigurationPropertiesScan("com.ai.config")
@EnableScheduling
public class AiCsPlatformApplication {

    /**
     * 进程入口。
     *
     * <p>注意：不要在本方法里做业务初始化。启动期校验统一放在
     * {@link com.ai.config.StartupConfigValidator}，保证「校验失败 = 启动失败」这一条路径唯一。
     *
     * @param args 命令行参数（可覆盖配置项，如 {@code --server.port=7071} 用于起第二个实例）
     */
    public static void main(String[] args) {
        SpringApplication.run(AiCsPlatformApplication.class, args);
    }
}
