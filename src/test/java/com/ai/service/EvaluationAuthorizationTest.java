package com.ai.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 评测上下文丢失时必须在发出请求前拒绝。
 * @author ai-cs-platform
 */
class EvaluationAuthorizationTest {
    /** 无上下文只允许普通部署。 */
    @Test
    void missingPermission() {
        assertThrows(IllegalStateException.class, () -> EvaluationAuthorization.check(true, null));
        assertDoesNotThrow(() -> EvaluationAuthorization.check(false, null));
    }
}
