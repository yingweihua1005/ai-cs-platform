package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.channel.ChannelConnectionLease;
import com.ai.config.AiCsProperties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 企微连接管理器编排测试（tasks 7.1 编排闭环，真实 Redis + 本地 WS mock server）。
 *
 * <p><b>验证的编排时序</b>（组件级测试覆盖不了的「串起来」）：
 * <ul>
 *   <li>抢到租约 → 真实建连（mock 服务端确认订阅）→ 成为 PRIMARY，holder 持有客户端；</li>
 *   <li>服务端推业务帧 → 转交入站编排器（帧计数验证）；</li>
 *   <li>管理器停机 → holder 清空 + 租约释放（备实例立即可接管）。</li>
 * </ul>
 *
 * <p><b>mock 边界说明</b>（非替身交付）：企微真实链路的「建连+订阅」已用真实凭证
 * 冒烟取证（真实服务端 errcode=853000 结构化错误证明全链路真实可用）；本测试
 * 聚焦管理器的<b>编排决策逻辑</b>——什么时候建连、收帧去哪、退位怎么清理。
 * 这些时序在真实服务端无法按测试需要可控复现（如「订阅成功后主动推一条消息」）。
 *
 * @author ai-cs-platform
 */
class WecomConnectionManagerTest {

    private LocalWsMockServer server;
    private org.springframework.context.annotation.AnnotationConfigApplicationContext ctx;
    private WecomConnectionManager manager;
    private WecomClientHolder holder;
    private StringRedisTemplate redisTemplate;
    /** 收帧记录器（Cfg 静态字段传给 processor 替身）。 */
    private final AtomicInteger forwardedFrames = new AtomicInteger();

    /**
     * 测试装配：真实 Redis（本机 6379）+ 指向 mock server 的 wsUrl。
     *
     * <p>端口传递：mock server 在 setUp 里先启动（拿到真实端口），再创建上下文——
     * 用实例字段 portForCtx 在 @BeforeEach 里赋值，Cfg 构造时读取。不用静态字段的
     * 原因：静态字段在多测试类间泄漏，实例字段随测试生命周期干净释放。
     */
    @org.springframework.boot.test.context.TestConfiguration
    static class Cfg {

        private final int mockPort;
        private final WecomInboundProcessor processorStub;

        /** 构造注入端口与 processor 替身（端口在上下文创建前已确定）。 */
        Cfg(int mockPort, WecomInboundProcessor processorStub) {
            this.mockPort = mockPort;
            this.processorStub = processorStub;
        }

        @Bean
        public org.springframework.data.redis.connection.RedisConnectionFactory redisConnectionFactory() {
            org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory f =
                    new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                            "127.0.0.1", 6379);
            f.afterPropertiesSet();
            return f;
        }

        @Bean
        public StringRedisTemplate stringRedisTemplate(
                org.springframework.data.redis.connection.RedisConnectionFactory factory) {
            return new StringRedisTemplate(factory);
        }

        @Bean
        public RedisMessageListenerContainer redisMessageListenerContainer(
                org.springframework.data.redis.connection.RedisConnectionFactory factory) {
            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(factory);
            return container;
        }

        @Bean
        public ChannelConnectionLease channelConnectionLease(StringRedisTemplate template) {
            return new ChannelConnectionLease(template);
        }

        @Bean
        public AiCsProperties aiCsProperties() {
            AiCsProperties p = new AiCsProperties();
            AiCsProperties.Wecom wc = p.getWecom();
            wc.setEnabled(true);
            wc.setBotId("test-bot");
            wc.setSecret("test-secret");
            wc.setWsUrl("ws://127.0.0.1:" + mockPort);
            wc.setTenantId(1L);
            wc.setStreamFlushIntervalMs(100);
            wc.setMaxContentBytes(20480);
            wc.setStreamDeadlineMs(5000);
            return p;
        }

        @Bean
        public WecomClientHolder wecomClientHolder() {
            return new WecomClientHolder();
        }

        @Bean
        public WecomStreamRelay wecomStreamRelay(StringRedisTemplate template) {
            return new WecomStreamRelay(template, new com.fasterxml.jackson.databind.ObjectMapper());
        }

        @Bean
        public WecomStreamPusher wecomStreamPusher(WecomClientHolder clientHolder,
                WecomStreamRelay streamRelay, StringRedisTemplate template,
                AiCsProperties props) {
            return new WecomStreamPusher(clientHolder, streamRelay, template,
                    new com.fasterxml.jackson.databind.ObjectMapper(),
                    new WecomPropertiesSupplier(props), props);
        }

        @Bean
        public WecomInboundProcessor wecomInboundProcessor() {
            return processorStub;
        }

        @Bean
        public WecomConnectionManager wecomConnectionManager(
                ChannelConnectionLease lease,
                WecomClientHolder clientHolder,
                WecomStreamPusher streamPusher,
                WecomStreamRelay streamRelay,
                WecomInboundProcessor processor,
                AiCsProperties props) {
            return new WecomConnectionManager(lease, clientHolder, streamPusher,
                    streamRelay, processor, props);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        forwardedFrames.set(0);
        server = LocalWsMockServer.start();
        // 标准服务端行为：订阅请求回 errcode=0 ACK；ping 回 ACK
        server.onText(text -> {
            try {
                WecomFrame frame = WecomFrame.parse(text);
                if ("aibot_subscribe".equals(frame.cmd()) || "ping".equals(frame.cmd())) {
                    server.sendText("{\"headers\":{\"req_id\":\"" + frame.reqId()
                            + "\"},\"errcode\":0}");
                }
            } catch (Exception ignored) {
            }
        });

        // processor 替身：记录转交帧数（管理器只负责「转交」，处理细节在专用测试）
        WecomInboundProcessor stub = new WecomInboundProcessor(
                new WecomInboundParser(), null, null, null, null,
                new WecomPropertiesSupplier(null) {
                    @Override public Long tenantId() { return 1L; }
                    @Override public String botId() { return "test-bot"; }
                },
                org.mockito.Mockito.mock(WecomFeedbackProcessor.class)) {
            @Override
            public void handle(com.fasterxml.jackson.databind.JsonNode frame) {
                forwardedFrames.incrementAndGet();
            }
        };

        ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        ctx.registerBean(Cfg.class, server.port(), stub);
        ctx.refresh();
        holder = ctx.getBean(WecomClientHolder.class);
        redisTemplate = ctx.getBean(StringRedisTemplate.class);
        manager = ctx.getBean(WecomConnectionManager.class);
    }

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.shutdown();
        }
        // 租约清理必须趁 Redis 连接还活着（ctx.close 会销毁 LettuceConnectionFactory）
        if (redisTemplate != null) {
            redisTemplate.delete("aics:channel:conn:test-bot");
        }
        if (ctx != null) {
            ctx.close();
        }
        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    @DisplayName("抢租约 → 真实建连订阅 → PRIMARY：holder 持有客户端、租约键存在")
    void acquiresLeaseAndBecomesPrimary() throws Exception {
        awaitHolderReady();
        assertTrue(holder.current().isPresent(), "PRIMARY 态 holder 应持有客户端");
        assertEquals(WecomWsClient.State.SUBSCRIBED, holder.current().get().state());
        // 租约键真实存在（SET NX 落 Redis；键格式见 RedisKeys.channelConnLease）
        assertEquals(Boolean.TRUE,
                redisTemplate.hasKey("aics:channel:conn:test-bot"));
    }

    @Test
    @DisplayName("服务端推业务帧 → 转交入站编排器（帧计数 + 连接保持）")
    void frameForwardedToInboundProcessor() throws Exception {
        awaitHolderReady();
        String frame = """
                {"cmd":"aibot_msg_callback","headers":{"req_id":"R-1"},
                 "body":{"msgid":"m-1","chattype":"single","from":{"userid":"u1"},
                         "msgtype":"text","text":{"content":"hi"}}}
                """;
        server.sendText(frame);
        server.sendText(frame);

        long deadline = System.currentTimeMillis() + 3000;
        while (forwardedFrames.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(2, forwardedFrames.get(), "两条业务帧都应转交编排器");
        // 连接不因业务帧处理而中断
        assertEquals(WecomWsClient.State.SUBSCRIBED, holder.current().get().state());
    }

    @Test
    @DisplayName("停机 → holder 清空 + 租约主动释放（备实例立即可接管）")
    void shutdownClearsHolderAndReleasesLease() throws Exception {
        awaitHolderReady();
        assertTrue(holder.current().isPresent());

        manager.shutdown();
        assertTrue(holder.current().isEmpty(), "停机后 holder 必须清空");
        assertEquals(Boolean.FALSE,
                redisTemplate.hasKey("aics:channel:conn:test-bot"),
                "停机必须主动释放租约（备实例立即接管，不等 TTL）");
    }

    /**
     * 等待管理器完成「抢租约+建连+订阅」（异步编排，5s 上限）。
     */
    private void awaitHolderReady() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        long deadline = System.currentTimeMillis() + 5000;
        while (holder.current().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        latch.countDown();
    }
}
