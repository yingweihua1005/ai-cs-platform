package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import com.ai.dto.DistillationResult;
import com.ai.entity.Turn;
import com.ai.service.SessionDistillationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * M3 蒸馏纯逻辑单测（JSON 强校验 / token 预算截断 / 配置默认值 / 退避档）。
 *
 * <p>不依赖 DB/ES/模型，只验证判定分支；真实链路 E2E 证据见 test-report-m3.md。
 */
class M3DistillationUnitTest {

    private SessionDistillationService service() {
        return new SessionDistillationService(null, null, null, null, null, null,
                new ObjectMapper(), null);
    }

    @Test
    void parseStrictAcceptsValidJsonWithFencesAlreadyStripped() throws Exception {
        String raw = "{\"summary\":\"用户偏好简洁回答，喜欢游泳。\",\"memories\":["
                + "{\"content\":\"用户偏好简洁回答\",\"kind\":\"PREFERENCE\"}]}";
        DistillationResult r = service().parseStrict(raw, 3);
        assertEquals("用户偏好简洁回答，喜欢游泳。", r.getSummary());
        assertEquals(1, r.getMemories().size());
        assertEquals("PREFERENCE", r.getMemories().get(0).getKind());
    }

    @Test
    void parseStrictRejectsMissingFieldsAndOverLimit() {
        assertThrows(Exception.class, () -> service().parseStrict("", 3));
        assertThrows(Exception.class, () -> service().parseStrict("not-json", 3));
        assertThrows(Exception.class, () -> service().parseStrict("{\"memories\":[]}", 3));
        assertThrows(Exception.class, () -> service().parseStrict("{\"summary\":\"x\"}", 3));
        String overLimit = "{\"summary\":\"x\",\"memories\":["
                + "{\"content\":\"a\"},{\"content\":\"b\"},{\"content\":\"c\"},{\"content\":\"d\"}]}";
        assertThrows(Exception.class, () -> service().parseStrict(overLimit, 3));
    }

    @Test
    void transcriptTruncationKeepsRecentTurnsWithinBudget() {
        List<Turn> turns = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            Turn t = new Turn();
            t.setId((long) i);
            t.setUserMessage("第" + i + "轮问题" + "x".repeat(100));
            t.setAnswer("第" + i + "轮答复" + "y".repeat(100));
            turns.add(t);
        }
        String transcript = service().buildTranscript(turns, 100);
        // 预算 100 token ≈ 400 字符，单轮约 220 字符 → 只保留最近 1~2 轮，且不含最早轮次
        assertTrue(transcript.length() < 800, "截断后长度应受预算约束: " + transcript.length());
        assertTrue(!transcript.contains("第1轮问题"), "最早轮次应被裁掉");
        assertTrue(transcript.contains("第20轮"), "最近轮次应保留");
    }

    @Test
    void summaryJsonContainsOnlyAcceptedMemoriesNotPiiRejectedOnes() throws Exception {
        // 回归 Bug1：模型产出 2 条记忆，其中 1 条含手机号被 PII 过滤丢弃；
        // summary_json 只应含 accepted 的那条，被拒内容不得残留（此前序列化原始 parsed 会漏）。
        String raw = "{\"summary\":\"用户偏好游泳。\",\"memories\":["
                + "{\"content\":\"用户偏好简洁回答\",\"kind\":\"PREFERENCE\"},"
                + "{\"content\":\"手机号 13812345678\",\"kind\":\"FACT\"}]}";
        DistillationResult parsed = service().parseStrict(raw, 3);
        DistillationResult.Memory clean = parsed.getMemories().get(0);

        ObjectMapper mapper = new ObjectMapper();
        String json = service().serializeSummary(parsed, List.of(clean), mapper);

        assertTrue(json.contains("用户偏好简洁回答"), "被接受的记忆应进 summary_json");
        assertFalse(json.contains("13812345678"), "PII 拒写的记忆不得进 summary_json");
        assertEquals(1, mapper.readTree(json).get("memories").size(), "memories 应只含 accepted 一条");
    }

    @Test
    void validateSupersedesIdRejectsHallucinatedAndCrossUserIds() {
        java.util.Set<Long> candidates = java.util.Set.of(3L, 7L, 11L);
        assertEquals(7L, SessionDistillationService.validateSupersedesId(7L, candidates),
                "清单内的合法 id 原样保留");
        assertNull(SessionDistillationService.validateSupersedesId(999L, candidates),
                "模型幻觉的 id 必须归 null，降级为新增");
        assertNull(SessionDistillationService.validateSupersedesId(3L, java.util.Set.of()),
                "空候选清单不接受任何更正");
        assertNull(SessionDistillationService.validateSupersedesId(null, candidates),
                "无更正引用保持 null");
    }

    @Test
    void distillationConfigDefaultsAreSane() {
        AiCsProperties.Distillation cfg = new AiCsProperties.Distillation();
        assertEquals(Boolean.TRUE, cfg.getEnabled());
        assertEquals(600_000L, cfg.getIdleTimeoutMs());
        assertEquals(60_000, cfg.getScanIntervalMs());
        assertEquals(3, cfg.getMaxMemories());
        assertEquals(20, cfg.getCorrectionCandidateLimit(), "更正候选有界，默认 20");
        assertEquals(3, cfg.getMaxRetries());
        assertEquals(List.of(1_000L, 5_000L, 15_000L), cfg.getRetryDelaysMs());
        assertEquals(3_600_000L, cfg.getFailedRecheckIntervalMs());
    }
}
