package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.config.AiCsProperties;
import com.ai.entity.SessionSummary;
import com.ai.repository.SessionSummaryRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 跨会话摘要查询单测（2026-12-12）：只取 summary 不取 memories、坏 JSON 跳过。
 */
class SessionSummaryQueryServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** extractSummary：只返回 summary 字段，memories 明细一律不进注入段。 */
    @Test
    void extractSummaryReturnsOnlySummaryNotMemories() {
        SessionSummaryQueryService svc = new SessionSummaryQueryService(
                mock(SessionSummaryRepository.class), mapper, new AiCsProperties());
        String json = "{\"summary\":\"用户偏好简洁回答\","
                + "\"memories\":[{\"content\":\" secret detail \",\"kind\":\"PREFERENCE\"}]}";

        String result = svc.extractSummary(json);

        assertEquals("用户偏好简洁回答", result);
        assertTrue(!result.contains("secret detail"), "memories 明细不得进入摘要注入段");
    }

    /** extractSummary：JSON 非法/空/缺字段一律返回 null，由调用方跳过该份。 */
    @Test
    void extractSummaryToleratesBrokenJson() {
        SessionSummaryQueryService svc = new SessionSummaryQueryService(
                mock(SessionSummaryRepository.class), mapper, new AiCsProperties());
        assertNull(svc.extractSummary(null));
        assertNull(svc.extractSummary("   "));
        assertNull(svc.extractSummary("not json"));
        assertNull(svc.extractSummary("{}")); // 缺 summary
    }

    /** recentSummaries：查 DONE 摘要、按时间正序返回、条数有界、坏 JSON 被跳过。 */
    @Test
    void recentSummariesAreOrderedBoundedAndSkipBroken() {
        SessionSummaryRepository repo = mock(SessionSummaryRepository.class);
        AiCsProperties props = new AiCsProperties();
        props.getMemory().setSummaryInjectionLimit(2);
        SessionSummaryQueryService svc = new SessionSummaryQueryService(repo, mapper, props);

        SessionSummary older = summary(1L, "{\"summary\":\"旧摘要\"}",
                LocalDateTime.of(2026, 12, 1, 10, 0));
        SessionSummary newer = summary(2L, "{\"summary\":\"新摘要\"}",
                LocalDateTime.of(2026, 12, 2, 10, 0));
        SessionSummary broken = summary(3L, "bad-json",
                LocalDateTime.of(2026, 12, 3, 10, 0));
        // 仓库按 created_at 倒序返回（最新在前）
        when(repo.list(any(LambdaQueryWrapper.class))).thenReturn(List.of(broken, newer, older));

        List<String> result = svc.recentSummaries(1L, "u1");

        assertEquals(List.of("旧摘要", "新摘要"), result, "坏 JSON 跳过，其余按旧→新正序");
    }

    /** 开关关（limit=0）时不查库，直接返回空（有界防线）。 */
    @Test
    void zeroLimitSkipsQuery() {
        SessionSummaryRepository repo = mock(SessionSummaryRepository.class);
        AiCsProperties props = new AiCsProperties();
        props.getMemory().setSummaryInjectionLimit(0);
        SessionSummaryQueryService svc = new SessionSummaryQueryService(repo, mapper, props);

        assertTrue(svc.recentSummaries(1L, "u1").isEmpty());
        verify(repo, org.mockito.Mockito.never()).list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

    private static SessionSummary summary(long sessionId, String json, LocalDateTime createdAt) {
        SessionSummary s = new SessionSummary();
        s.setId(sessionId);
        s.setSessionId(sessionId);
        s.setTenantId(1L);
        s.setUserId("u1");
        s.setSummaryJson(json);
        s.setStatus("DISTILL_DONE");
        s.setCreatedAt(createdAt);
        return s;
    }
}
