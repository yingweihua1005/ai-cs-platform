package com.ai.diagnostic;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 检查传输计数与上报覆盖的独立性。
 * @author ai-cs-platform
 */
class EvaluationUsageTest {
    /** 三次登记、两次报告与重复回调应保留 2/3。 */
    @Test
    void missingReportKeepsDenominator() {
        var usage = new EvaluationUsage();
        assertEquals("NOT_APPLICABLE", usage.snapshot().get("state"));
        var first = usage.start("MAIN", "primary");
        first.accept("data: {\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2}}");
        first.record(7L, 2L, null);
        usage.start("GUARD", "small");
        usage.start("DOMAIN", "primary").record(3L, 2L, 0L);
        var result = usage.snapshot();
        assertNull(result.get("cached"));
        assertEquals("small", usage.versions().get("GUARD"));
        assertEquals("primary", usage.versions().get("DOMAIN"));
        assertEquals(3, result.get("calls"));
        assertEquals(2, result.get("reported"));
        assertEquals(10L, result.get("input"));
        assertEquals("PARTIAL", result.get("state"));
    }
}
