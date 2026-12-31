package com.ai.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 验证无可靠映射时拒绝推断澄清成功。
 * @author ai-cs-platform
 */
class EvaluationFactsTest {
    /** 拦截优先，未识别状态不得默认为正常回答或追问。 */
    @Test
    void classification() {
        assertEquals("BLOCKED", EvaluationFacts.classify("BLOCK", "NOT_RUN", null));
        assertEquals("UNKNOWN", EvaluationFacts.classify("PASS", "PASS", "NEW_REASON"));
        assertEquals("NORMAL", EvaluationFacts.classify("PASS", "PASS", "ACCEPTED"));
        assertEquals("UNVERIFIED", EvaluationFacts.classify("PASS", "PASS", "UNVERIFIED_RESULT"));
    }
}
