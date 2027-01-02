package com.ai.knowledge;

import com.ai.config.AiCsProperties;
import com.ai.knowledge.KnowledgeUnavailableException.Reason;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 知识检索编排服务（R2）：配额 → 熔断 → 重试 → 客户端调用 → 指标与诊断。
 *
 * <p><b>为什么需要这一层</b>：{@link KnowledgeClient} 只负责「一次 HTTP 调用 + 解析」，
 * 韧性、配额、观测三件事各有自己的失败语义与顺序要求，混在客户端里会让「一次尝试」与
 * 「一次检索」的边界模糊（重试 2 次算 1 次还是 2 次检索？指标怎么记？诊断 attempts 怎么填？）。
 * 本类把「一次检索」定义清楚：**从工具调用进入到拿到结果/失败为止的全部尝试**。
 *
 * <p><b>执行顺序为什么是这样</b>（每一步的顺序都有理由）：
 * <ol>
 *   <li><b>配额先于熔断</b>：配额是平台侧闸门，超限不该计入 8083 的健康统计——
 *       先判配额可避免单租户刷爆配额把熔断器打开、影响其他租户；</li>
 *   <li><b>熔断先于调用</b>：熔断器打开时直接快速失败，不再发请求——
 *       这是熔断的意义（保护已经挂掉的服务，也保护本轮次的延迟预算）；</li>
 *   <li><b>重试包在熔断内侧</b>：重试只针对暂时性故障，由本类显式循环实现而非
 *       resilience4j 的 {@code Retry} 装饰器——因为需要把「实际尝试次数」如实记进诊断，
 *       装饰器会把 attempts 藏起来。</li>
 * </ol>
 *
 * <p><b>多实例</b>：本类无状态；配额在 Redis（跨实例一致），熔断器状态在进程内
 * （design §5 显式承认的有意局部状态）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeSearchService {
    /** @return 仅保留通过诊断白名单的文档标识。命中文档相同不代表索引或文档修订相同。 */
    private static java.util.Map<String, String> references(KnowledgePackResult pack) {
        java.util.Map<String, String> refs = new java.util.TreeMap<>();
        refs.put("knowledge.index", "UNPINNED");
        for (var block : pack.blocks()) {
            String id = com.ai.diagnostic.SafeSummary.identifier(block.documentId());
            if (id != null && com.ai.diagnostic.SafeSummary.identifier("knowledge.document." + id) != null) {
                refs.put("knowledge.document." + id, "UNPINNED");
            } else {
                refs.put("knowledge.redacted", "UNKNOWN");
            }
        }
        return refs;
    }


    /** 每次尝试之间的退避基数（毫秒）：第 2 次尝试前等 base，第 3 次前等 base*2。 */
    private static final long RETRY_BACKOFF_BASE_MS = 200L;

    private final AiCsProperties properties;
    private final KnowledgeClient client;
    private final KnowledgeRateLimiter rateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final KnowledgeMetrics metrics;
    private final KnowledgeDiagnostics diagnostics;

    /**
     * 执行一次知识检索（含配额、熔断、重试、观测）。
     *
     * <p>本方法**不做任何 query 改写**（D2）：{@code query} 逐字符原样送 8083。
     *
     * @param query   检索词，原样透传
     * @param turnId  轮次 ID（诊断归属用）；为 null 时诊断记录被丢弃，业务不受影响
     * @param tenantId 租户 ID（配额键）
     * @return 8083 的判定与证据块
     * @throws KnowledgeUnavailableException 配额超限/熔断打开/重试耗尽/调用失败
     */
    public KnowledgePackResult search(String query, Long turnId, long tenantId) {
        long startNanos = System.nanoTime();
        int attempts = 0;
        // 配额：频率与并发两道闸门。必须 finally 释放并发槽位（成功/失败/异常三条路径）
        try {
            rateLimiter.acquire(tenantId);
        } catch (KnowledgeUnavailableException rejected) {
            // 尚未获得槽位，不得释放其他请求的计数，也不得把本地拒绝计作 HTTP。
            recordUnavailable(rejected, query, turnId, elapsedMs(startNanos), 0);
            throw rejected;
        }
        try {
            // 熔断：打开时直接抛 CallNotPermittedException，转成平台自己的 reason 枚举
            if (circuitBreaker.getState() == CircuitBreaker.State.OPEN) {
                throw new KnowledgeUnavailableException(Reason.CIRCUIT_OPEN, "circuit_open");
            }

            var version = com.ai.diagnostic.TurnTrace.current().versionCall("RAG", "rag.strategy");
            KnowledgeUnavailableException last = null;
            int maxAttempts = Math.max(1, properties.getKnowledge().getMaxAttempts());
            for (int i = 1; i <= maxAttempts; i++) {
                attempts = i;
                int attempt = i;
                try {
                    // 把单次尝试交给熔断器统计：成功/失败都会被记录，用于计算失败率
                    KnowledgePackResult result = circuitBreaker.executeSupplier(() -> {
                        var http = com.ai.diagnostic.TurnTrace.current().child("HTTP", "知识服务 · context/pack");
                        var cfg = properties.getKnowledge();
                        http.attr("attempt", attempt).attr("topK", cfg.getTopK())
                                .attr("budget", cfg.getBudget()).attr("timeoutMs", cfg.getTimeoutMs());
                        try (var ignored = http.enter()) {
                            // SDK 可能切换线程，使用平台注入的租户，每次重试都要核权。
                            http.authorize(properties.getEvaluation().reserved(tenantId));
                            var observation = version.start();
                            KnowledgePackResult pack;
                            try {
                                pack = client.search(query);
                                observation.finish("RETURNED", references(pack));
                            } finally {
                                observation.finish("FAILED");
                            }
                            http.attr("blockCount", pack.blockCount())
                                    .attr("decision", KnowledgeMetrics.decisionLabel(pack.decision()));
                            http.finish("OK", "知识服务已响应");
                            return pack;
                        } catch (KnowledgeUnavailableException failure) {
                            http.finish("FAILED", failure.getReason().name());
                            throw failure;
                        }
                    });
                    recordSuccess(result, query, turnId, elapsedMs(startNanos), attempts);
                    return result;
                } catch (KnowledgeUnavailableException e) {
                    last = e;
                    // 只有暂时性故障才重试；401/4100/429/格式错误重试只会加剧故障或纯浪费
                    if (!KnowledgeResilienceConfig.retryable(e.getReason()) || i >= maxAttempts) {
                        throw e;
                    }
                    metrics.recordRetry(e.getReason());
                    log.warn("知识检索第 {} 次尝试失败（{}），退避后重试", i, e.getReason());
                    backoff(i);
                }
            }
            // 循环正常结束只可能是重试耗尽（上面已 throw），这里属防御性兜底
            throw last != null ? last
                    : new KnowledgeUnavailableException(Reason.CONNECT, "no_attempt");
        } catch (KnowledgeUnavailableException e) {
            recordUnavailable(e, query, turnId, elapsedMs(startNanos), attempts);
            throw e;
        } catch (CallNotPermittedException e) {
            // resilience4j 在熔断器打开时抛这个：转成平台自己的 reason 枚举，
            // 让上层（工具层/诊断/指标）不需要知道 resilience4j 的存在
            KnowledgeUnavailableException wrapped =
                    new KnowledgeUnavailableException(Reason.CIRCUIT_OPEN, "circuit_open", e);
            // executeSupplier 在执行前拒绝，最后一轮没有发出网络请求。
            recordUnavailable(wrapped, query, turnId, elapsedMs(startNanos), Math.max(0, attempts - 1));
            throw wrapped;
        } finally {
            // 并发槽位必须在 finally 释放：成功、失败、异常三条路径都不能漏
            rateLimiter.release(tenantId);
        }
    }

    /**
     * 记录一次成功检索的指标与诊断。
     *
     * @param result    8083 返回结果
     * @param query     检索词
     * @param turnId    轮次 ID
     * @param elapsedMs 平台侧端到端耗时
     * @param attempts  实际尝试次数
     */
    private void recordSuccess(KnowledgePackResult result, String query, Long turnId,
                              long elapsedMs, int attempts) {
        metrics.recordSuccess(result.decision(), result.confidence(), elapsedMs);
        // outcome 推导：只有 ANSWER_FROM_EVIDENCE 算「有依据」，
        // ESCALATE 与 BLOCKED_BY_POLICY 都是「8083 正常给了判定但没依据」
        String outcome = result.answerable()
                ? KnowledgeMetrics.OUTCOME_HIT : KnowledgeMetrics.OUTCOME_EMPTY;
        List<String> docIds = new ArrayList<>();
        for (KnowledgePackResult.Block b : result.blocks()) {
            if (b.documentId() != null && !b.documentId().isBlank()) {
                docIds.add(b.documentId());
            }
        }
        // 诊断只入队，不写 DB（D-R2-6：工具线程不在轮次线程上，写入由收口统一完成）
        diagnostics.record(turnId, new KnowledgeDiagnostics.Record(
                outcome, null, result.decision(), result.confidence(),
                result.blockCount(), docIds, result.totalChars(), result.truncated(),
                result.droppedBlocks(), elapsedMs, attempts, query));
    }

    /**
     * 记录一次不可用的指标与诊断。
     *
     * @param e         不可用异常
     * @param query     检索词
     * @param turnId    轮次 ID
     * @param elapsedMs 平台侧端到端耗时
     * @param attempts  实际尝试次数
     */
    private void recordUnavailable(KnowledgeUnavailableException e, String query, Long turnId,
                                   long elapsedMs, int attempts) {
        metrics.recordUnavailable(e.getReason(), elapsedMs);
        // 不可用场景没有 decision/confidence/docIds：填 0/空，让诊断节点字段齐全便于查询
        diagnostics.record(turnId, new KnowledgeDiagnostics.Record(
                KnowledgeMetrics.OUTCOME_UNAVAILABLE, e.getReason().name(),
                null, null, 0, List.of(), 0, false, 0, elapsedMs, attempts, query));
    }

    /**
     * 尝试间退避（第 n 次失败后等 {@code base * n} 毫秒）。
     *
     * <p>为什么需要退避：立刻重试对「8083 正在重启」这类场景几乎无效，
     * 还会让本轮次的延迟预算白白消耗。
     *
     * @param attempt 第几次尝试失败
     */
    private void backoff(int attempt) {
        try {
            Thread.sleep(RETRY_BACKOFF_BASE_MS * attempt);
        } catch (InterruptedException ie) {
            // 恢复中断标志：轮次取消靠这个信号让上层感知，不恢复会让取消静默失效
            Thread.currentThread().interrupt();
            throw new KnowledgeUnavailableException(Reason.INTERRUPTED, "backoff_interrupted", ie);
        }
    }

    /** 计算起止纳秒差的毫秒值（不小于 0）。 */
    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
