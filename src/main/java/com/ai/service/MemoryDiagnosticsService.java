package com.ai.service;

import com.ai.entity.MemoryInjectionTrace;
import com.ai.repository.MemoryInjectionTraceRepository;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 记忆注入诊断写入服务（V12，codex P1-5）。
 *
 * <p><b>为什么在 service 层</b>：架构门禁（ArchConventionsTest 规则③）规定 com.ai.memory 包
 * 不得直接依赖 repository；诊断落库必须经 service。本类收口 trace 的构造与写入，
 * 中间件只传已编码的 JSON 字符串与标量，不碰 repository、不拼 entity。
 *
 * <p><b>失败隔离</b>：诊断是旁路观测，写入异常一律吞掉 + WARN，绝不传染主对话。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryDiagnosticsService {

    private final MemoryInjectionTraceRepository traceRepository;

    /**
     * 记录一轮「条目召回」注入诊断：候选 → 淘汰 → 真正注入。
     *
     * @param candidateJson     ES 原始候选 ID（JSON 数组，保留排名）
     * @param rejectedJson      淘汰明细（JSON 数组）
     * @param injectedJson      真正注入的记忆 ID（JSON 数组）
     * @param summaryIdsJson    摘要 ID（JSON 数组），摘要通道填、条目通道传 "[]"
     * @param summaryCount      注入摘要份数
     * @param latencyMs         耗时毫秒
     * @param degradeReason     降级原因，成功为 null
     */
    public void recordRecall(long tenantId, String userId, String sessionId,
                             String candidateJson, String rejectedJson, String injectedJson,
                             String summaryIdsJson, int summaryCount,
                             int latencyMs, String degradeReason) {
        try {
            MemoryInjectionTrace trace = new MemoryInjectionTrace();
            trace.setTenantId(tenantId);
            trace.setUserId(userId);
            trace.setSessionId(sessionId);
            trace.setCandidateIds(candidateJson);
            trace.setRejectedJson(rejectedJson);
            trace.setInjectedIds(injectedJson);
            trace.setSummaryIds(summaryIdsJson == null ? "[]" : summaryIdsJson);
            trace.setSummaryCount(summaryCount);
            trace.setLatencyMs(latencyMs);
            trace.setDegradeReason(degradeReason);
            trace.setCreatedAt(LocalDateTime.now());
            traceRepository.save(trace);
        } catch (Exception e) {
            log.warn("召回诊断落库失败（不影响对话）：{}", e.getMessage());
        }
    }

    /**
     * 记录一轮「摘要注入」诊断：只有 summaryIds 有值，条目通道字段留空。
     */
    public void recordSummary(long tenantId, String userId, String sessionId,
                              String summaryIdsJson, int summaryCount) {
        recordRecall(tenantId, userId, sessionId, "[]", "[]", "[]",
                summaryIdsJson, summaryCount, 0, null);
    }
}
