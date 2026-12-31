package com.ai.config;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 轮次执行线程池：有界池 + 有界队列 + 明确拒绝策略（tasks 2.5 / 9.4）。
 *
 * <p><b>为什么不能无界</b>：无界队列在高并发下会把请求全部堆进内存，OOM 前系统看似正常，
 * 一旦 OOM 整个实例崩溃，比明确拒绝更糟。有界 + 拒绝是背压的正确姿势。
 *
 * <p><b>多实例</b>：每个 Pod 有自己的执行池，容量按单实例配置；全局配额由 Redis 的
 * 租户并发计数统一约束（见 TurnRateLimiter），两层一起构成完整背压。
 *
 * @author ai-cs-platform
 */
@Configuration
public class TurnExecutorConfig {

    /** Tomcat 停止接流后、共享连接停止前先排空轮次。 */
    private static final int DRAIN_PHASE = Integer.MAX_VALUE - 2048;

    /** 轮次执行器 Bean 名，供 TurnService 注入。 */
    public static final String TURN_EXECUTOR = "turnExecutor";

    /**
     * 构建轮次执行器。
     *
     * <p>拒绝策略用 AbortPolicy：队列满时直接抛 RejectedExecutionException，
     * 由提交层转成 CAPACITY_EXHAUSTED（503）返回，绝不静默丢弃让调用方干等。
     */
    @Bean(name = TURN_EXECUTOR)
    public ThreadPoolTaskExecutor turnExecutor(AiCsProperties properties) {
        AiCsProperties.Capacity cap = properties.getCapacity();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(cap.getTurnExecutorCoreSize());
        executor.setMaxPoolSize(cap.getTurnExecutorMaxSize());
        executor.setQueueCapacity(cap.getTurnExecutorQueueCapacity());
        executor.setThreadNamePrefix("aics-turn-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // 优雅停机：容器 shutdown 时等待在途轮次收口（tasks 9.2）
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        return executor;
    }

    /**
     * Spring 的线程池销毁回调晚于 Lettuce 停止，仅设置等待销毁不能保护在途轮次。
     * 主动在生命周期停止阶段排空，超出执行池的等待窗口后由共享进度接管。
     * @param executor 当前进程唯一轮次池
     * @return 只影响本地接流和排空顺序的生命周期组件
     */
    @Bean
    public SmartLifecycle turnDrain(
            @org.springframework.beans.factory.annotation.Qualifier(TURN_EXECUTOR) ThreadPoolTaskExecutor executor) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public int getPhase() {
                return DRAIN_PHASE;
            }

            @Override
            public void start() {
                running = true;
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public void stop() {
                running = false;
                executor.shutdown();
            }
        };
    }
}
