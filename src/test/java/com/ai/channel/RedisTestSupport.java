package com.ai.channel;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * 渠道相关单测的 Redis 测试支撑：提供直连本地 Redis 的连接工厂。
 *
 * <p>为什么集中在这里：渠道测试（租约/去重/映射）都需要真实 Redis 原子语义，
 * 各自建工厂会重复代码且端口/配置漂移风险高。统一从环境变量取地址，
 * 缺省 127.0.0.1:6379（与 application.yml 的缺省一致）。
 *
 * <p>为什么不用 Spring 上下文：这些单测只需 RedisTemplate 的原子操作，
 * 拉起整个 Spring 上下文（含 MySQL/ES/Kafka 依赖）会让测试变慢且引入无关脆弱性。
 * Lettuce 工厂不 shareNativeConnection 时每个模板独立连接，可在单 JVM 内
 * 模拟多实例客户端。
 *
 * @author ai-cs-platform
 */
public final class RedisTestSupport {

    private RedisTestSupport() {
        // 工具类禁止实例化
    }

    /**
     * 创建直连本地 Redis 的 Lettuce 连接工厂。
     *
     * <p>地址优先取环境变量 AICS_TEST_REDIS（host:port），缺省 127.0.0.1:6379；
     * 关闭共享原生连接（shareNativeConnection=false），让每个 template 持有
     * 独立 TCP 连接——单 JVM 内模拟两个「Pod」时行为与真实多进程一致。
     *
     * @return 已就绪的连接工厂（Lettuce 惰性建连，首次命令时真正握手）
     */
    public static LettuceConnectionFactory connectionFactory() {
        String addr = System.getenv().getOrDefault("AICS_TEST_REDIS", "127.0.0.1:6379");
        String[] parts = addr.split(":");
        RedisStandaloneConfiguration config =
                new RedisStandaloneConfiguration(parts[0], Integer.parseInt(parts[1]));
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        // 多实例模拟的关键：禁用连接共享，每个 template 独立连接
        factory.setShareNativeConnection(false);
        // 新版 Spring Data Redis 要求显式启动工厂（非 Spring 托管时不会自动 afterPropertiesSet 启动）
        factory.start();
        // 命令超时用 Lettuce 默认值（60s）：本地 Redis 毫秒级响应，无需收紧
        return factory;
    }
}
