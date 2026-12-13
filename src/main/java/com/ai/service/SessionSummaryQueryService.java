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
 * 跨会话摘要查询（2026-12-12，V12 增强）：取当前用户最近 N 份已完成蒸馏摘要。
 *
 * <p><b>只取摘要、不取 memories</b>：memories 明细走 M2 每轮向量召回，重复注入会双份且挤 token。
 * 本服务刻意把"摘要文本"作为唯一正文产出，memories 字段即便存在于 JSON 也不返回给模型。
 *
 * <p><b>V12 诊断增强</b>：{@link #recentSummaryItems} 额外返回 summary ID，供注入 trace 记录
 * "本轮到底注入了哪几份摘要"，满足 codex P1-5 的诊断真实性要求。
 *
 * <p><b>身份隔离</b>：AgentScope 执行线程无 ThreadLocal 身份，显式设置 TenantContext 快照，
 * 让 MyBatis-Plus 租户拦截器加正确条件；user_id 再显式等值一次，双保险防跨用户串摘要。
 *
 * <p><b>失败不吞</b>：单份 JSON 解析失败跳过并 WARN；DB 异常向上抛由中间件降级。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionSummaryQueryService {

    /** 蒸馏终态：只有 DONE 的摘要才可被注入。 */
    private static final String SUMMARY_DISTILL_DONE = "DISTILL_DONE";

    private final SessionSummaryRepository summaryRepository;
    private final ObjectMapper objectMapper;
    private final AiCsProperties properties;

    /** 一条可注入摘要：id 用于诊断 trace，text 用于注入正文。 */
    public record SummaryItem(long id, String text) {
    }

    /**
     * 取当前用户最近 N 份 DONE 摘要的纯文本（保持兼容；时间正序）。
     */
    public List<String> recentSummaries(long tenantId, String userId) {
        return recentSummaryItems(tenantId, userId).stream().map(SummaryItem::text).toList();
    }

    /**
     * 取最近 N 份摘要的「id + 文本」（V12 诊断）：id 进 trace，文本进注入段。
     *
     * <p>返回时间正序（旧→新），读起来像连贯回顾。条数有界 Config(summaryInjectionLimit)，
     * 防一次注入撑爆模型输入。用 list + Java 层排序规避 MP 拦截器改写 SQL 时 last() 失效隐患。
     *
     * @return 摘要项列表（可能为空）；JSON 解析失败的摘要跳过
     */
    public List<SummaryItem> recentSummaryItems(long tenantId, String userId) {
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
            List<SessionSummary> ordered = new ArrayList<>(rows);
            ordered.sort(Comparator.comparing(SessionSummary::getCreatedAt,
                    Comparator.nullsLast(Comparator.naturalOrder())));
            List<SummaryItem> items = new ArrayList<>(ordered.size());
            for (SessionSummary row : ordered) {
                String text = extractSummary(row.getSummaryJson());
                if (text != null && !text.isBlank() && row.getId() != null) {
                    items.add(new SummaryItem(row.getId(), text));
                }
            }
            return items;
        } finally {
            TenantContext.clear();
        }
    }

    /** 从 summary_json 解析出 summary 字段；只返回 summary，忽略 memories。 */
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
