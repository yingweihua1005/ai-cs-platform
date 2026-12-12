package com.ai.agent.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.channel.RedisTestSupport;
import com.ai.common.BizException;
import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.service.SessionLease;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;
import redis.clients.jedis.JedisPooled;

/** 通过两个独立 Redis 客户端验证接管后的写入隔离。 */
class LeaseFencedStateStoreTest {

    /** 旧轮次失权后，即使使用无条件保存也不能覆盖新实例提交的分支快照。 */
    @Test
    void rejectsPreviousOwnerAfterTakeover() {
        long sessionId = System.nanoTime() & Long.MAX_VALUE;
        String session = sessionId + ":mix:ORDER";
        String user = "1:fence-test";
        String key = "agent_state";
        var firstFactory = RedisTestSupport.connectionFactory();
        var secondFactory = RedisTestSupport.connectionFactory();
        var firstRedis = new StringRedisTemplate(firstFactory);
        var secondRedis = new StringRedisTemplate(secondFactory);
        String address = System.getenv().getOrDefault("AICS_TEST_REDIS", "127.0.0.1:6379");
        try (var jedis = new JedisPooled("redis://" + address)) {
            var firstLease = new SessionLease(firstRedis);
            var secondLease = new SessionLease(secondRedis);
            var firstFence = new LeaseFencedStateStore(firstRedis);
            var secondFence = new LeaseFencedStateStore(secondRedis);
            var delegate = RedisAgentStateStore.builder().jedisClient(jedis)
                    .keyPrefix(LeaseFencedStateStore.KEY_PREFIX).build();
            var oldContext = context(user, session, "旧轮次");
            var newContext = context(user, session, "新轮次");
            String firstToken = firstLease.tryAcquire(sessionId, Duration.ofMinutes(1));
            try (var oldPermit = firstFence.open(oldContext, firstToken)) {
                bindForSave(firstFence, oldContext);
                firstLease.release(sessionId, firstToken);
                String secondToken = secondLease.tryAcquire(sessionId, Duration.ofMinutes(1));
                try (var newPermit = secondFence.open(newContext, secondToken)) {
                    bindForSave(secondFence, newContext);
                    var newStore = secondFence.protect(delegate);
                    assertEquals(1L, newStore.saveIfVersion(user, session, key, newContext.getAgentState(), 0L));
                    assertThrows(BizException.class,
                            () -> firstFence.protect(delegate).save(user, session, key, oldContext.getAgentState()));
                    assertThrows(BizException.class,
                            () -> newStore.saveIfVersion(user, session, key, newContext.getAgentState(), 0L));
                    assertEquals("新轮次", delegate.get(user, session, key, AgentState.class)
                            .orElseThrow().getContext().getFirst().getTextContent());
                }
            } finally {
                delegate.delete(user, session);
                secondRedis.delete(RedisKeys.sessionLease(sessionId));
            }
        } finally {
            firstFactory.destroy();
            secondFactory.destroy();
        }
    }

    /** 使用真实 SDK 推理链和 Redis，证明输入准入拒绝不会把超限问题留给后续轮次。 */
    @Test
    void sdkBudgetRejectionDoesNotPersistQuestion() {
        long sessionId = System.nanoTime() & Long.MAX_VALUE;
        String session = String.valueOf(sessionId);
        String user = "1:fence-budget-test";
        var factory = RedisTestSupport.connectionFactory();
        var redis = new StringRedisTemplate(factory);
        var lease = new SessionLease(redis);
        String address = System.getenv().getOrDefault("AICS_TEST_REDIS", "127.0.0.1:6379");
        try (var jedis = new JedisPooled("redis://" + address)) {
            var delegate = RedisAgentStateStore.builder().jedisClient(jedis)
                    .keyPrefix(LeaseFencedStateStore.KEY_PREFIX).build();
            var fence = new LeaseFencedStateStore(redis);
            var token = new AiCsProperties.Token();
            token.setMaxInputTokens(1);
            var counter = new SimpleMeterRegistry();
            var budget = new InputTokenBudgetMiddleware(token, counter);
            // 准入必须在发出真实 HTTP 调用前拒绝，测试不连接任何模型服务。
            var model = OpenAIChatModel.builder().apiKey("offline-test").modelName("offline-test").build();
            var agent = ReActAgent.builder().name("lease-budget-test").model(model)
                    .middleware(budget).middleware(fence).stateStore(fence.protect(delegate)).build();
            var context = RuntimeContext.builder().userId(user).sessionId(session).build();
            String owner = lease.tryAcquire(sessionId, Duration.ofMinutes(1));
            try (var permit = fence.open(context, owner)) {
                assertThrows(RuntimeException.class,
                        () -> agent.streamEvents("显著超过一 token 的测试问题", context).blockLast(Duration.ofSeconds(5)));
                assertEquals(1.0, counter.counter("aics.token.input.rejected").count());
                assertFalse(delegate.get(user, session, "agent_state", AgentState.class).isPresent());
                assertTrue(owner.equals(redis.opsForValue().get(RedisKeys.sessionLease(sessionId))));
            } finally {
                delegate.delete(user, session);
                lease.release(sessionId, owner);
            }
        } finally {
            factory.destroy();
        }
    }

    /** 构造 SDK 执行中持有的状态引用。 */
    private RuntimeContext context(String user, String session, String text) {
        var context = RuntimeContext.builder().userId(user).sessionId(session).build();
        context.setAgentState(AgentState.builder().userId(user).sessionId(session)
                .addMessage(Msg.builder().role(MsgRole.USER).textContent(text).build()).build());
        return context;
    }

    /** 使用生产中间件注册待写快照，同时校验测试客户端持有 Redis 租约。 */
    private void bindForSave(LeaseFencedStateStore fence, RuntimeContext context) {
        fence.onReasoning(null, context, new ReasoningInput(List.of(), List.of(), null), input -> Flux.empty())
                .blockLast();
    }
}
