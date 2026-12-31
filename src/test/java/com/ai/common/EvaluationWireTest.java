package com.ai.common;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 按独立计算的固定字节向量检查两仓协议互操作性，不调用或替代任何外部服务。 */
class EvaluationWireTest {
    /** 中文按字节计长，换行或域变化必须使签名失配。 */
    @Test
    void framesUseUtf8ByteLength() {
        String key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
        String raw = "{\"text\":\"中文\",\"n\":null}\n";
        String proof = EvaluationWire.sign("receipt", "test-1", raw, key);
        assertEquals("1f7f50869eda945e51666b11e3e3633f7748b800598a1a6d1076ca83857d3d33", proof);
        assertFalse(EvaluationWire.matches(proof, EvaluationWire.sign("manifest", "test-1", raw, key)));
        assertFalse(EvaluationWire.matches(proof, EvaluationWire.sign("receipt", "test-1", raw.strip(), key)));
        assertFalse(EvaluationWire.matches(proof, null));
        assertThrows(IllegalArgumentException.class, () -> EvaluationWire.sign("receipt", "test-1", raw, ""));
    }
}
