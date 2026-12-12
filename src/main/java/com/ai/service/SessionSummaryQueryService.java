package com.ai.service;

import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.dto.DistillationResult;
import com.ai.entity.SessionSummary;
import com.ai.repository.SessionSummaryRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 跨会话摘要查询（2026-12-12）：取当前用户最近 N 份已完成蒸馏摘要，只提取 summary 文本。
 *
 * <p><b>只取摘要、不取 memories</b>：memories 明细已走 M2 每轮向量召回，重复注入会双份且挤占 token。
 * 本服务刻意把"摘要文本"作为唯一产出，memories 字段即便存在于 JSON 也不返回给调用方。
 *
 * <p><b>身份隔离</b>：查询在 AgentScope 执行线程（无 ThreadLocal 身份）调用，显式设置 TenantContext
 * 快照，让 MyBatis-Plus 租户拦截器加正确条件；user_id 再显式等值一次，双保险防跨用户串摘要。
 *
 * <p><b>失败不吞</b>：单份 JSON 解析失败跳过该份并 WARN（一份坏摘要不该拖垮其余与注入），
 * DB 异常向上抛由中间件降级（本轮不注入、对话照常）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionSummaryQueryService {

    /** 蒸馏终态：只有 DONE 的摘要才可被注入（PENDING/FAILED 内容未定稿）。 */
    private static final String SUMMARY_DISTILL_DONE = "DISTILL_DONE";

    private final SessionSummaryRepository summaryRepository;
    private final ObjectMapper objectMapper;
    private final AiCsProperties properties;

    /**
     * 取当前用户最近 N 份 DONE 摘要的 summary 文本（按创建时间倒序，返回时保持"旧→新"顺序）。
     *
     * <p>返回顺序为时间正序（最旧的在前、最新的在后），让注入段读起来像一段连贯的回顾。
     * 条数有界（{@code ai.cs.memory.summary-injection-limit}），防止一次注入撑爆模型输入。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID（租户内唯一）
     * @return summary 文本列表（可能为空）；JSON 解析失败的摘要被跳过
     */
    public List<String> recentSummaries(long tenantId, String userId) {
        int limit = properties.getMemory().getSummaryInjectionLimit();
        if (limit <= 0) {
            return List.of();
        }
        TenantContext.set(tenantId, userId);
        try {
            List<SessionSummary> rows = summaryRepository.list(new LambdaQueryWrapper<SessionSummary>()
                    .eq(SessionSummary::getUserId, userId)
                    .eq(SessionSummary::getStatus, SUMMARY_DISTILL_DONE)
                    .orderByDesc(SessionSummary::getCreatedAt)
                    .last("LIMIT " + limit));
            // 用 list + Java 层倒序：规避 MP 租户拦截器改写 SQL 时 last() 可能失效的隐患（M2 教训）。
            // 先复制到可变列表再排序：repository.list 可能返回不可变列表（如测试/某些实现），
            // 直接 sort 会抛 UnsupportedOperationException。
            List<SessionSummary> ordered = new ArrayList<>(rows);
            ordered.sort(Comparator.comparing(SessionSummary::getCreatedAt,
                    Comparator.nullsLast(Comparator.naturalOrder())));
            List<String> summaries = new ArrayList<>(ordered.size());
            for (SessionSummary row : ordered) {
                String text = extractSummary(row.getSummaryJson());
                if (text != null && !text.isBlank()) {
                    summaries.add(text);
                }
            }
            return summaries;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 从 summary_json 解析出 summary 字段（纯逻辑，供单测直接验证）。
     *
     * <p>只返回 summary，忽略 memories——这是"不重复注入条目"的关键。
     * JSON 非法或字段缺失返回 null（调用方跳过该份），不抛异常打断注入。
     *
     * @param summaryJson 蒸馏落库的结构化 JSON
     * @return summary 文本；解析失败返回 null
     */
    String extractSummary(String summaryJson) {
        if (summaryJson == null || summaryJson.isBlank()) {
            return null;
        }
        try {
            DistillationResult parsed = objectMapper.readValue(summaryJson, DistillationResult.class);
            return parsed == null ? null : parsed.getSummary();
        } catch (Exception e) {
            log.warn("摘要 JSON 解析失败，跳过该份：{}", e.getClass().getSimpleName());
            return null;
        }
    }
}
