package com.ai.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis Pub/Sub 监听容器：SSE 实例用它订阅轮次事件频道（tasks 2.7）。
 *
 * <p>为什么需要一个显式 Bean：Spring Boot 不会自动创建 {@link RedisMessageListenerContainer}，
 * 而 SSE 端点要在运行期动态 addMessageListener（每个 turnId 一个频道），
 * 必须有这个容器才能注册订阅。容器本身线程安全，多实例各自订阅各自持有的 SSE 连接对应频道。
 *
 * <p>任务执行线程发布事件（convertAndSend），SSE 实例订阅——两者通过 Redis 解耦，
 * 因此「执行实例 A、SSE 连接在实例 B」的多实例场景也能收到实时增量（CONSTITUTION §5）。
 *
 * @author ai-cs-platform
 */
@Configuration
public class RedisPubSubConfig {

    /** 创建订阅容器；具体频道由 TurnController 在 SSE 请求到来时动态注册。 */
    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(RedisConnectionFactory connectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        // 订阅线程异常不致命：单条消息解析失败不应让整个订阅容器停摆
        container.setErrorHandler(e -> org.slf4j.LoggerFactory.getLogger(RedisPubSubConfig.class)
                .warn("Redis 订阅回调异常：{}", e.getMessage()));
        return container;
    }
}
