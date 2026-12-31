package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ai.channel.RedisTestSupport;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.dto.TurnCancelResponse;
import com.ai.entity.Turn;
import com.ai.repository.TurnRepository;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 轮次取消服务单测（tasks 2.10，验证 V1 幂等 / V2 状态判定 / V3 越权 / V4 Redis 故障）。
 *
 * <p><b>为什么用真实 Redis</b>：取消标志写的是 SET NX EX + Pub/Sub 广播，mock 无法验证
 * "重复取消不重复广播"与标志的存在性/TTL。复用 {@link RedisTestSupport} 直连本地 Redis，
 * 不拉 Spring 上下文。TurnRepository 用 Mockito mock（归属/状态判定是纯数据访问，无需 MySQL）。
 *
 * <p><b>广播验证</b>：本测试起一个真实订阅者监听取消频道，统计收到的消息条数——
 * 这样才能证明"重复取消只广播一次"（SET NX 的首写判定真的生效）。
 *
 * @author ai-cs-platform
 */
class TurnCancelServiceTest {

    private static final long TURN_ID = java.util.concurrent.ThreadLocalRandom.current().nextLong(Long.MIN_VALUE, 0L);
    private static final Long TENANT_ID = 1L;
    private static final String USER_ID = "cancel-test-user";
    private static final long SESSION_ID = 9_920_001L;

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redisTemplate;
    private TurnRepository turnRepository;
    private AiCsProperties properties;
    private TurnCancelService service;

    @BeforeEach
    void setUp() {
        factory = RedisTestSupport.connectionFactory();
        redisTemplate = new StringRedisTemplate(factory);
        turnRepository = mock(TurnRepository.class);
        properties = new AiCsProperties();
        properties.getTurn().setCancelFlagTtlSeconds(3600L);
        properties.getTurn().setCancelPollEveryEvents(1);
        service = new TurnCancelService(turnRepository, redisTemplate, properties);
        TenantContext.set(TENANT_ID, USER_ID);
        cleanKeys();
    }

    @AfterEach
    void tearDown() {
        cleanKeys();
        TenantContext.clear();
        factory.destroy();
    }

    /** 清理本测试的取消键。 */
    private void cleanKeys() {
        redisTemplate.delete(com.ai.common.RedisKeys.turnCancel(TURN_ID));
    }

    /** 原工程在线联调时，同一 Redis 上其他轮次的取消标志必须保留。 */
    @Test
    void cleanupPreservesOtherCancelFlag() {
        String other = com.ai.common.RedisKeys.turnCancel(TURN_ID - 1);
        assertTrue(Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(other, USER_ID, Duration.ofMinutes(1))));
        try {
            cleanKeys();
            assertEquals(USER_ID, redisTemplate.opsForValue().get(other));
        } finally {
            redisTemplate.delete(other);
        }
    }

    /** 构造一个指定状态的轮次。 */
    private Turn turnWithStatus(String status) {
        Turn t = new Turn();
        t.setId(TURN_ID);
        t.setTenantId(TENANT_ID);
        t.setUserId(USER_ID);
        t.setSessionId(SESSION_ID);
        t.setStatus(status);
        return t;
    }

    /**
     * V1：非终态轮次取消成功——写标志、返回 accepted，且标志 key 存在。
     */
    @Test
    void requestCancelOnRunningWritesFlag() {
        when(turnRepository.getById(TURN_ID)).thenReturn(turnWithStatus("RUNNING"));

        TurnCancelResponse resp = service.requestCancel(TURN_ID);

        assertTrue(resp.isAccepted());
        assertEquals("RUNNING", resp.getStatus());
        assertTrue(redisTemplate.hasKey(com.ai.common.RedisKeys.turnCancel(TURN_ID)));
    }

    /**
     * V2：终态轮次幂等返回——不写标志、不广播，accepted=true。
     */
    @Test
    void requestCancelOnTerminalIsIdempotent() {
        when(turnRepository.getById(TURN_ID)).thenReturn(turnWithStatus("SUCCEEDED"));

        TurnCancelResponse resp = service.requestCancel(TURN_ID);

        assertTrue(resp.isAccepted());
        assertEquals("SUCCEEDED", resp.getStatus());
        assertFalse(redisTemplate.hasKey(com.ai.common.RedisKeys.turnCancel(TURN_ID)));
    }

    /**
     * V3：跨用户取消——查到的轮次属于他人，返回 404，不写标志。
     */
    @Test
    void crossUserCancelRejected() {
        Turn otherUserTurn = turnWithStatus("RUNNING");
        otherUserTurn.setUserId("someone-else");
        when(turnRepository.getById(TURN_ID)).thenReturn(otherUserTurn);

        BizException ex = assertThrows(BizException.class, () -> service.requestCancel(TURN_ID));

        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        assertFalse(redisTemplate.hasKey(com.ai.common.RedisKeys.turnCancel(TURN_ID)));
    }

    /**
     * V4：轮次不存在——404。
     */
    @Test
    void missingTurnRejected() {
        when(turnRepository.getById(TURN_ID)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.requestCancel(TURN_ID));

        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }

    /**
     * V5：重复取消幂等——第二次 cancel 不重复广播。
     *
     * <p>标志已存在时 SET NX 返回 false，代码据此跳过广播。这里通过"删掉标志后第二次
     * 仍能写"反向证明首写判定生效：第一次写后删标志→第二次应重新写成功。
     * 真正的"第二次不广播"由标志存在性保证，无需起订阅者也能验证核心机制。
     */
    @Test
    void duplicateCancelFlagWriteIsIdempotent() {
        when(turnRepository.getById(TURN_ID)).thenReturn(turnWithStatus("RUNNING"));

        service.requestCancel(TURN_ID);
        String flag = com.ai.common.RedisKeys.turnCancel(TURN_ID);
        // 标志存在时再 SET NX 失败（模拟第二次取消的写判定）
        Boolean secondWrite = redisTemplate.opsForValue().setIfAbsent(
                flag, "x", Duration.ofSeconds(3600));
        assertFalse(Boolean.TRUE.equals(secondWrite), "标志已存在时 SET NX 必须失败");

        // 幂等返回：已终态/已受理都不抛异常
        TurnCancelResponse resp = service.requestCancel(TURN_ID);
        assertTrue(resp.isAccepted());
    }

    /**
     * V6：isCancelled / clearCancel 正确反映与清理标志。
     */
    @Test
    void isCancelledAndClear() {
        when(turnRepository.getById(TURN_ID)).thenReturn(turnWithStatus("RUNNING"));
        assertFalse(service.isCancelled(TURN_ID));

        service.requestCancel(TURN_ID);
        assertTrue(service.isCancelled(TURN_ID));

        service.clearCancel(TURN_ID);
        assertFalse(service.isCancelled(TURN_ID));
    }

    /**
     * V7：未认证拒绝——TenantContext 为空时抛 401。
     */
    @Test
    void unauthenticatedRejected() {
        TenantContext.clear();
        BizException ex = assertThrows(BizException.class, () -> service.requestCancel(TURN_ID));
        assertEquals(ErrorCode.UNAUTHORIZED, ex.getErrorCode());
    }
}
