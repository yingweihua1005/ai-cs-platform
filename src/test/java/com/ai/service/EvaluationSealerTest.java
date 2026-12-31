package com.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 封存不改变终态时间，也不能接受已签发的事实作为输入。
 * @author ai-cs-platform
 */
class EvaluationSealerTest {
    /** 签发时间来自封存者。 */
    @Test
    void sealsOnce() throws Exception {
        var json = new ObjectMapper();
        var original = json.createObjectNode().put("status", "FAILED").put("terminalAt", "2026-01-01T00:00:00Z");
        var now = Instant.parse("2026-01-01T00:00:01Z");
        byte[] raw = EvaluationSealer.materialize(json.writeValueAsBytes(original), now);
        var sealed = json.readTree(raw);
        assertEquals(original.get("terminalAt"), sealed.get("terminalAt"));
        assertEquals(now.toString(), sealed.get("sealedAt").textValue());
        assertThrows(IllegalArgumentException.class, () -> EvaluationSealer.materialize(raw, now));
    }
}
