package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import com.ai.config.TurnExecutorConfig;
import org.junit.jupiter.api.Test;

/**
 * 检查同一进程的身份分流和队列边界。真实令牌、签名和工作台验收另走双端链路。
 * @author ai-cs-platform
 */
class EvaluationCoexistenceTest {

    /** 普通账号即使编号相同也没有评测身份，关闭通道后不能沿用历史授权。 */
    @Test
    void at34RequiresBothIdentifiersAndEnabledChannel() {
        var channel = new AiCsProperties.Evaluation();
        channel.setTenantId(1001L);
        channel.setAccountId(2002L);
        channel.setEnabled(true);
        assertTrue(channel.accepts(1001L, "2002"));
        assertFalse(channel.accepts(1001L, "2003"));
        assertFalse(channel.accepts(1002L, "2002"));
        assertFalse(channel.accepts(null, "2002"));
        channel.setEnabled(false);
        assertFalse(channel.accepts(1001L, "2002"));
        assertTrue(channel.reserved(1001L));
        assertFalse(channel.reserved(1002L));
    }

    /** 并发提交时，普通轮次与评测使用独立有界队列。 */
    @Test
    void at35QueuesAreSeparateAndBounded() {
        var props = new AiCsProperties();
        var capacity = props.getCapacity();
        capacity.setTurnExecutorCoreSize(1);
        capacity.setTurnExecutorMaxSize(2);
        capacity.setTurnExecutorQueueCapacity(3);
        capacity.setTenantMaxConcurrentTurns(2);
        var config = new TurnExecutorConfig();
        var ordinary = config.turnExecutor(props);
        var dedicated = config.evaluationExecutor(props);
        ordinary.initialize();
        dedicated.initialize();
        try {
            assertNotSame(ordinary.getThreadPoolExecutor().getQueue(), dedicated.getThreadPoolExecutor().getQueue());
            assertTrue(ordinary.getQueueCapacity() == 3 && dedicated.getQueueCapacity() == 2);
        } finally {
            dedicated.shutdown();
            ordinary.shutdown();
        }
    }
}
