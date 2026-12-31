package com.ai.service;

import com.ai.common.TenantContext;
import com.ai.diagnostic.TurnTrace;
import com.ai.config.AiCsProperties;
import com.ai.dto.DistillationResult;
import com.ai.dto.ModelCallResult;
import com.ai.dto.ModelMessage;
import com.ai.entity.Session;
import com.ai.entity.SessionSummary;
import com.ai.entity.Turn;
import com.ai.entity.LongTermMemory;
import com.ai.repository.SessionRepository;
import com.ai.repository.SessionSummaryRepository;
import com.ai.repository.TurnRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * 会话蒸馏服务（M3）：会话关闭后，用真实小模型把整段对话提纯成「摘要 + 0~3 条长期记忆」。
 *
 * <p><b>定位</b>：长期记忆的确定性兜底（见 design-m3 §2.4）。M2 靠模型在对话中主动调
 * memory_save，会漏；本服务在会话结束后整体回顾一遍补位。两条写路径汇合到同一个
 * {@link LongTermMemoryService#save}，共用 PII 过滤 / MySQL 事实源 / embed / ES upsert，
 * 只是 source="DISTILL" 以便审计区分。
 *
 * <p><b>幂等</b>：session_summary.uk(session_id) 是基石。先落 PENDING 占位，再写记忆，
 * 最后置 DONE（写 summary_json）。中途崩溃留 PENDING/FAILED，下轮扫描可续；
 * 已 DONE 直接跳过，不再调模型、不再写记忆。并发下唯一键兜底（DuplicateKeyException 视为已存在）。
 *
 * <p><b>PII 双保险</b>：prompt 约束 + 代码侧复用 M2 正则。memory 命中丢弃该条并告警，
 * summary 命中则本轮判失败重试。prompt 不作唯一防线。
 *
 * <p><b>多实例</b>：本类无状态；调度线程无请求身份，所有 DB 访问前显式快照 TenantContext
 * （沿用 M2 教训），finally 清理防泄漏。服务本身单例可并发，水平扩无共享状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionDistillationService {

    /** 小模型输出可能包裹的 markdown 代码围栏开头（```json ... ```）。 */
    private static final String CODE_FENCE = "```";

    /** 会话摘要状态：蒸馏完成（终态，幂等跳过判定）。 */
    private static final String SUMMARY_STATUS_DISTILL_DONE = "DISTILL_DONE";

    private final SessionSummaryRepository summaryRepository;
    private final TurnRepository turnRepository;
    private final SessionRepository sessionRepository;
    private final LongTermMemoryService memoryService;
    private final ModelGateway modelGateway;
    private final AiCsProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    private Counter distilledCounter;
    private Counter memoriesWrittenCounter;
    private Counter failedCounter;
    private Counter rejectedPiiCounter;

    /** 注册蒸馏可观测计数器（完成 / 写入记忆 / 失败 / PII 拒写），供告警与容量观测。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        distilledCounter = meterRegistry.counter("aics.distillation.distilled");
        memoriesWrittenCounter = meterRegistry.counter("aics.distillation.memories_written");
        failedCounter = meterRegistry.counter("aics.distillation.failed");
        rejectedPiiCounter = meterRegistry.counter("aics.distillation.rejected_pii");
    }

    /** 蒸馏产出摘要，供上层决定写入的 summaryJson（避免重复 JSON 序列化）。 */
    /**
     * 把「真正写库的记忆」写回蒸馏产出并序列化为 summary_json（纯逻辑，供单测直接验证）。
     *
     * <p>这是「未写库内容不得落进摘要明细」的最后一道闸：入参 {@code written} 是逐条调用
     * save() 后仅保留 OK/DEGRADED 的条目。本方法强制用它覆盖 parsed 的原始 memories 再序列化，
     * 保证 summary_json.memories 与真正落库的长期记忆完全一致。PII 命中、墓碑拒写、去重
     * 跳过的条目都不会出现——它们没有对应事实源，留在摘要里只会误导后续解释（codex P1-3）。
     *
     * @param parsed   小模型原始结构化产出（其 memories 可能含被拒条目）
     * @param written  经 save() 确认写入成功（OK/DEGRADED）的记忆列表（可为空）
     * @param mapper   JSON 序列化器
     * @return 只含真正写入条目的 summary_json
     */
    String serializeSummary(DistillationResult parsed, List<DistillationResult.Memory> accepted,
                            ObjectMapper mapper) throws JsonProcessingException {
        parsed.setMemories(accepted);
        return mapper.writeValueAsString(parsed);
    }

    /**
     * 校验蒸馏产出的更正引用：只有落在候选清单内的 id 才有效，幻觉/越权 id 归 null（V12 更正语义）。
     *
     * <p>纯逻辑，供单测直接验证"模型编造 id 不得停用他人记忆"这一安全边界。
     *
     * @param proposed          模型给出的 supersedesId（可为 null）
     * @param validExistingIds  本次喂给模型的 ACTIVE 候选 id 集合
     * @return 有效引用原样返回；无效返回 null（降级为普通新增）
     */
    static Long validateSupersedesId(Long proposed, java.util.Set<Long> validExistingIds) {
        if (proposed == null || validExistingIds == null || !validExistingIds.contains(proposed)) {
            return null;
        }
        return proposed;
    }

    public record Outcome(String summaryJson, int memoriesWritten) {
    }

    /**
     * 步骤一：把空闲超时的 ACTIVE 会话置 CLOSED（只置位，不蒸馏）。
     *
     * <p>放在 service 层是为了遵守架构门禁（只有 service 可访问 repository）；
     * 扫描走 mapper 的 @InterceptorIgnore，置位按 id 更新不额外加租户条件。
     *
     * @return 本轮关闭的会话数
     */
    public int closeIdleSessions(AiCsProperties.Distillation cfg) {
        LocalDateTime cutoff = LocalDateTime.now().minusNanos(cfg.getIdleTimeoutMs() * 1_000_000L);
        List<Session> idle = sessionRepository.listIdleActiveSessions(cutoff, cfg.getBatchSize(),
                cfg.getMinSessionId(), cfg.getAccount());
        for (Session s : idle) {
            // 调度线程无请求身份：显式快照，否则 MyBatis-Plus 租户拦截器给 UPDATE 加 NULL 条件，
            // 静默影响 0 行（M2 已踩过同一陷阱）。用 session 自带的 tenant/user，不用外部传参。
            TenantContext.set(s.getTenantId(), s.getUserId());
            try {
                s.setStatus(Session.STATUS_CLOSED);
                s.setClosedAt(LocalDateTime.now());
                s.setUpdatedAt(LocalDateTime.now());
                sessionRepository.updateById(s);
            } finally {
                TenantContext.clear();
            }
        }
        if (!idle.isEmpty()) {
            log.info("空闲会话关闭：count={} cutoff={}", idle.size(), cutoff);
        }
        return idle.size();
    }

    /**
     * 步骤二：扫描 CLOSED 且待蒸馏的会话（含退避判定），供 Job 逐条蒸馏。
     */
    public List<Session> listDistillCandidates(AiCsProperties.Distillation cfg) {
        List<Long> delays = cfg.getRetryDelaysMs();
        long d1 = delays.size() > 0 ? delays.get(0) : 1_000L;
        long d2 = delays.size() > 1 ? delays.get(1) : 5_000L;
        long d3 = delays.size() > 2 ? delays.get(2) : 15_000L;
        return sessionRepository.listDistillCandidates(
                cfg.getMaxRetries(), LocalDateTime.now(), d1, d2, d3,
                cfg.getFailedRecheckIntervalMs(), cfg.getBatchSize(), cfg.getMinSessionId(), cfg.getAccount());
    }

    /**
     * 显式关闭会话（D-M3-1 辅路径）：只置 CLOSED + closed_at，不直接蒸馏。
     *
     * <p>归属校验沿用轮次链路：session 不属于当前租户/用户一律当作不存在，
     * 避免泄漏资源存在性（404 而非 403）。
     *
     * @return true 表示本次确实从 ACTIVE 置为 CLOSED；false 表示本就已关闭（幂等）
     * @throws com.ai.common.BizException 会话不存在或不属于当前用户
     */
    public boolean closeSession(long sessionId, long tenantId, String userId) {
        TenantContext.set(tenantId, userId);
        try {
            Session s = sessionRepository.getById(sessionId);
            if (s == null || !java.util.Objects.equals(tenantId, s.getTenantId())
                    || !userId.equals(s.getUserId())) {
                throw new com.ai.common.BizException(com.ai.common.ErrorCode.NOT_FOUND);
            }
            if (Session.STATUS_CLOSED.equals(s.getStatus())) {
                // 重复关闭幂等：不重复置位，不产生第二条摘要
                return false;
            }
            s.setStatus(Session.STATUS_CLOSED);
            s.setClosedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            sessionRepository.updateById(s);
            log.info("会话显式关闭：sessionId={} tenant={} user={}", sessionId, tenantId, userId);
            return true;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 蒸馏单个已关闭会话。身份从 session 行取，不信任外部传参。
     *
     * @return 成功产出；已 DONE 或空会话返回带空摘要的 Outcome（仍推进 DONE）
     * @throws Exception 小模型调用 / JSON 校验 / summary PII 命中等可重试失败
     */
    public Outcome distill(Session session) throws Exception {
        long tenantId = session.getTenantId();
        String userId = session.getUserId();
        long sessionId = session.getId();
        AiCsProperties.Distillation cfg = properties.getDistillation();

        // 身份快照：调度线程无 ThreadLocal 身份，显式设置供租户拦截器使用（M2 教训）
        TenantContext.set(tenantId, userId);
        try {
            var main = TurnTrace.current();
            var load = main.child("DISTILL_READ", "读取已关闭会话与历史记忆");
            SessionSummary summary = findOrCreatePlaceholder(session, tenantId, userId);
            if (summary != null && SUMMARY_STATUS_DISTILL_DONE.equals(summary.getStatus())) {
                load.finish("OK", "已有摘要，跳过重复执行");
                log.debug("会话蒸馏已 DONE，跳过：sessionId={}", sessionId);
                return new Outcome(summary.getSummaryJson(), 0);
            }

            // 1. 取该会话 SUCCEEDED turn 的问答对（按 id 升序）
            List<Turn> turns = listSucceededTurns(sessionId);
            String transcript = buildTranscript(turns, cfg.getMaxInputTokens());

            // 2. 取已有 ACTIVE 记忆作为冲突识别上下文（V12 更正语义，design §3.2）。
            // 调度线程无身份：listActiveForCorrection 内部显式设/清 TenantContext。
            List<LongTermMemory> existing = memoryService.listActiveForCorrection(
                    tenantId, userId, cfg.getCorrectionCandidateLimit());
            java.util.Set<Long> validExistingIds = new java.util.HashSet<>();
            for (LongTermMemory em : existing) {
                if (em.getId() != null) {
                    validExistingIds.add(em.getId());
                }
            }

            // 读取纠错候选会清理线程身份，即使没有新条目也必须恢复，确保摘要能提交。
            TenantContext.set(tenantId, userId);
            load.attr("historyTurns", turns.size()).attr("candidates", existing.size())
                    .attr("summaryId", summary.getId()).attr("retryCount", summary.getRetryCount())
                    .finish("OK", "已准备对话和纠错候选");
            // 3. 调真实小模型 + 结构化输出（禁本地模拟）
            String raw = callSmallForJson(transcript, cfg.getMaxMemories(), existing);
            var review = main.child("MEMORY_CHECK", "校验提取结果与隐私");
            DistillationResult parsed = parseStrict(raw, cfg.getMaxMemories());

            // 3. PII 双保险：summary 命中判失败；单条 memory 命中丢弃并告警
            String summaryText = parsed.getSummary() == null ? "" : parsed.getSummary().trim();
            if (summaryText.isEmpty()) {
                throw new IllegalStateException("蒸馏产出空 summary");
            }
            if (memoryService.containsPii(summaryText)) {
                rejectedPiiCounter.increment();
                throw new IllegalStateException("摘要命中 PII/订单号/金额模式，本轮判失败重试");
            }
            List<DistillationResult.Memory> accepted = acceptedMemories(parsed, sessionId);

            review.attr("candidates", parsed.getMemories().size()).attr("count", accepted.size())
                    .attr("removed", parsed.getMemories().size() - accepted.size())
                    .finish("OK", accepted.isEmpty() ? "无可写入的稳定记忆" : "已筛选可写入条目");
            List<DistillationResult.Memory> actuallyWritten = persistMemories(
                    tenantId, userId, sessionId, turns, accepted, validExistingIds);
            int written = actuallyWritten.size();

            // 5. 置摘要 DONE（写 summary_json）。上下文已在步骤 4 每条后重建。
            // 用 serializeSummary 强制把「真正写入」的条目覆盖原始 memories——
            // 命中 PII、墓碑拒写、去重跳过、未写库的条目一律不进摘要（codex P1-2/P1-3）。
            var commit = main.child("SUMMARY_SAVE", "提交会话摘要").attr("summaryId", summary.getId());
            String summaryJson = serializeSummary(parsed, actuallyWritten, objectMapper);
            summary.setStatus(SUMMARY_STATUS_DISTILL_DONE);
            summary.setSummaryJson(summaryJson);
            summary.setLastError(null);
            summary.setUpdatedAt(LocalDateTime.now());
            if (!summaryRepository.updateById(summary)) {
                throw new IllegalStateException("摘要未成功更新");
            }
            commit.attr("memoryCount", written).finish("OK", "会话摘要已提交");
            distilledCounter.increment();
            log.info("会话蒸馏完成：sessionId={} turns={} memories={}", sessionId, turns.size(), written);
            return new Outcome(summaryJson, written);
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 本轮蒸馏判失败：retry_count+1，按次数置回 PENDING 或终态 FAILED（脱敏错误原因）。
     * 独立于 distill 的 try/finally，调度线程无身份，同样显式快照。
     */
    public void markFailed(Session session, String reason) {
        long tenantId = session.getTenantId();
        String userId = session.getUserId();
        TenantContext.set(tenantId, userId);
        try {
            SessionSummary summary = findBySession(session.getId());
            if (summary == null) {
                summary = createPlaceholder(session, tenantId, userId);
            }
            int retries = (summary.getRetryCount() == null ? 0 : summary.getRetryCount()) + 1;
            summary.setRetryCount(retries);
            summary.setLastError(safeError(reason));
            // 统一置 FAILED：扫描 SQL 用 retry_count < maxRetries + 退避时间决定是否重捞，
            // 达到上限则不再命中扫描（终态），语义全在扫描侧，不在本处二分状态。
            summary.setStatus("DISTILL_FAILED");
            boolean exhausted = retries >= properties.getDistillation().getMaxRetries();
            summaryRepository.updateById(summary);
            failedCounter.increment();
            log.warn("会话蒸馏失败：sessionId={} retry={} exhausted={} reason={}",
                    session.getId(), retries, exhausted, safeError(reason));
        } catch (Exception e) {
            log.error("会话蒸馏失败状态落库异常：sessionId={} reason={}", session.getId(), e.getMessage(), e);
        } finally {
            TenantContext.clear();
        }
    }

    /** 查摘要，不存在返回 null（租户条件由拦截器注入，调用方已设身份）。 */
    private SessionSummary findBySession(long sessionId) {
        List<SessionSummary> rows = summaryRepository.list(new LambdaQueryWrapper<SessionSummary>()
                .eq(SessionSummary::getSessionId, sessionId));
        // uk(session_id) 保证至多一条；用 list 而非 getOne，避免 MP 租户改写下 LIMIT 失效隐患（M2 教训）
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 取或建 PENDING 占位；并发下唯一键冲突视为已存在，回查返回。 */
    private SessionSummary findOrCreatePlaceholder(Session session, long tenantId, String userId) {
        SessionSummary existing = findBySession(session.getId());
        if (existing != null) {
            return existing;
        }
        return createPlaceholder(session, tenantId, userId);
    }

    /**
     * 落一条 DISTILL_PENDING 占位摘要，作为幂等锚点：先占位再计算，中途崩溃下轮扫描可续。
     * 并发下另一实例已插入时捕获唯一键冲突并回查以其为准，不抛错中断整批扫描。
     */
    private SessionSummary createPlaceholder(Session session, long tenantId, String userId) {
        SessionSummary placeholder = new SessionSummary();
        placeholder.setSessionId(session.getId());
        placeholder.setTenantId(tenantId);
        placeholder.setUserId(userId);
        placeholder.setStatus("DISTILL_PENDING");
        placeholder.setRetryCount(0);
        placeholder.setCreatedAt(LocalDateTime.now());
        placeholder.setUpdatedAt(LocalDateTime.now());
        try {
            summaryRepository.save(placeholder);
            return placeholder;
        } catch (DuplicateKeyException e) {
            // 并发关闭/扫描：另一实例已插，回查以其为准
            SessionSummary raced = findBySession(session.getId());
            if (raced == null) {
                throw new IllegalStateException("摘要占位唯一键冲突且回查不到：sessionId=" + session.getId(), e);
            }
            return raced;
        }
    }

    /** 该会话 SUCCEEDED 轮次（只读问答对，身份已由调用方快照）。 */
    private List<Turn> listSucceededTurns(long sessionId) {
        return turnRepository.list(new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getStatus, "SUCCEEDED")
                .orderByAsc(Turn::getId));
    }

    /**
     * 拼对话文本，按 token 预算截最近 N 轮（粗略按 4 字符 ≈ 1 token 估算，只用于截断，
     * 不参与计费）。超长时保留最近的轮次，语义最相关的近期对话不丢。
     */
    String buildTranscript(List<Turn> turns, int maxInputTokens) {
        int charBudget = maxInputTokens * 4;
        List<String> parts = new ArrayList<>();
        int used = 0;
        for (int i = turns.size() - 1; i >= 0; i--) {
            Turn t = turns.get(i);
            String piece = "第" + (i + 1) + "轮 用户：" + nullToEmpty(t.getUserMessage())
                    + "\n助手：" + nullToEmpty(t.getAnswer());
            if (used + piece.length() > charBudget) {
                break;
            }
            parts.add(piece);
            used += piece.length();
        }
        java.util.Collections.reverse(parts);
        return String.join("\n\n", parts);
    }

    /**
     * 调真实小模型，要求严格 JSON；去掉可能的 ```json 代码围栏后交严格解析。
     *
     * <p>V12 更正语义：把该用户已有 ACTIVE 记忆（id + 内容）作为「已有记忆清单」喂给模型，
     * 让它判断新事实是否覆盖某条旧记忆——这是 design §3.2「蒸馏时 conflict 提示」的落地。
     * 清单为空时 prompt 带空数组，模型自然不会输出 supersedesId，行为退化为只新增。
     *
     * @param transcript        对话文本
     * @param maxMemories       产出记忆上限
     * @param existingMemories  已有记忆（id + content），来自 memoryService.listActiveForCorrection
     */
    private String callSmallForJson(String transcript, int maxMemories,
                                    List<LongTermMemory> existingMemories) throws Exception {
        StringBuilder existing = new StringBuilder("[");
        if (existingMemories != null) {
            for (int i = 0; i < existingMemories.size(); i++) {
                if (i > 0) {
                    existing.append(',');
                }
                LongTermMemory m = existingMemories.get(i);
                // 只暴露 id 与内容；用 Jackson 转义内容里的引号/换行，避免破坏 JSON 形状
                existing.append("{\"id\":").append(m.getId())
                        .append(",\"content\":").append(objectMapper.writeValueAsString(m.getContent()))
                        .append('}');
            }
        }
        existing.append(']');
        String system = "你是会话记忆蒸馏器。只输出一个 JSON 对象，不要任何额外文字、不要代码围栏。"
                + "格式严格为 {\"summary\":\"整段会话的结构化摘要(中文,不超过200字)\","
                + "\"memories\":[{\"content\":\"值得长期记住的稳定事实或偏好,一句话,中文\","
                + "\"kind\":\"PREFERENCE或FACT\",\"supersedesId\":null或要覆盖的已有记忆id}]}。"
                + "memories 最多 " + maxMemories + " 条，没有值得记的就返回空数组。"
                + "若某条新事实与『已有记忆清单』中某条表达同一偏好/事实、只是更准确或更新，"
                + "把 supersedesId 设为那条已有记忆的 id（表示更正覆盖）；否则 supersedesId 用 null。"
                + "supersedesId 只能取清单里出现过的 id，不得编造。"
                + "严禁写入手机号、身份证号、订单号、银行卡号、单笔金额等 PII 或一次性业务数据。"
                + "仅从用户本次明确陈述提取，不把助手回答、用户提问或已有记忆当成新事实。"
                + "更正时 content 只写当前有效事实，不保留旧值或变化过程。"
                + "只提炼可跨会话复用的稳定信息；一次性问答、寒暄、临时任务不要写入。";
        String user = "<existing_memories>" + existing + "</existing_memories>\n"
                + "<transcript>\n" + transcript + "\n</transcript>";
        ModelCallResult result = modelGateway.callSmall(List.of(
                ModelMessage.system(system), ModelMessage.user(user)), "小模型 · 会话记忆提取");
        String text = result.getText() == null ? "" : result.getText().trim();
        if (text.startsWith(CODE_FENCE)) {
            int nl = text.indexOf('\n');
            if (nl > 0) {
                text = text.substring(nl + 1).trim();
            }
            if (text.endsWith(CODE_FENCE)) {
                text = text.substring(0, text.length() - CODE_FENCE.length()).trim();
            }
        }
        return text;
    }

    /** Jackson 强绑定 + 字段校验；失败如实抛，不塞占位。 */
    DistillationResult parseStrict(String raw, int maxMemories) throws Exception {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("蒸馏输出为空");
        }
        DistillationResult parsed = objectMapper.readValue(raw, DistillationResult.class);
        if (parsed.getSummary() == null || parsed.getSummary().isBlank()) {
            throw new IllegalStateException("蒸馏输出缺 summary 字段");
        }
        if (parsed.getMemories() == null) {
            throw new IllegalStateException("蒸馏输出缺 memories 字段");
        }
        if (parsed.getMemories().size() > maxMemories) {
            throw new IllegalStateException("蒸馏 memories 超过上限 " + maxMemories);
        }
        return parsed;
    }

    /** 错误原因脱敏截断：不把原始堆栈或疑似 PII 落库。 */
    private String safeError(String reason) {
        if (reason == null || reason.isBlank()) {
            return "unknown";
        }
        String oneLine = reason.replaceAll("[\\r\\n]+", " ").trim();
        return oneLine.length() > 400 ? oneLine.substring(0, 400) : oneLine;
    }

    /** 拼对话文本时把 null 字段转空串，避免字面量 "null" 污染送入小模型的 transcript。 */
    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /** 空内容和命中隐私策略的记忆不写入长期存储。 */
    private List<DistillationResult.Memory> acceptedMemories(DistillationResult parsed, long sessionId) {
        List<DistillationResult.Memory> accepted = new ArrayList<>();
        List<DistillationResult.Memory> rawMemories = parsed.getMemories() == null
                ? List.<DistillationResult.Memory>of() : parsed.getMemories();
        for (DistillationResult.Memory m : rawMemories) {
            if (m == null || m.getContent() == null || m.getContent().isBlank()) {
                continue;
            }
            if (memoryService.containsPii(m.getContent())) {
                rejectedPiiCounter.increment();
                log.warn("蒸馏记忆拒写（命中 PII）：sessionId={} kind={}", sessionId, m.getKind());
                continue;
            }
            accepted.add(m);
        }
        return accepted;
    }

    /** 入库、跳过和索引补偿分别展示，不能把跳过计入写入数量。 */
    private String writeNote(LongTermMemoryService.WriteResult result) {
        switch (result) {
            case OK:
                return "已完成写入流程";
            case DEGRADED:
                return "条目已保存，索引待补偿";
            case REJECTED_DUPLICATE:
                return "相同记忆已存在，已跳过";
            case REJECTED_DELETED:
                return "用户已删除这条记忆，已阻止重建";
            default:
                return "未通过写入条件";
        }
    }

    /** 安全校验完成后再按旧顺序写入并更正，返回确实写入的条目。 */
    private List<DistillationResult.Memory> persistMemories(long tenantId, String userId, long sessionId,
            List<Turn> turns, List<DistillationResult.Memory> accepted, java.util.Set<Long> validExistingIds) {
        // 4. 先写 0~3 条记忆（复用 M2 写路径），DEGRADED 也算落库成功。
        // 注意：LongTermMemoryService.save() 内部 finally 会 TenantContext.clear()，
        // 每写一条都会把本方法入口设的身份清掉，因此每条之后必须重建快照，
        // 否则第 5 步的 summary UPDATE 会因租户拦截器加 NULL 条件而静默影响 0 行
        // （现象：有记忆的会话反复被重蒸馏、重复写记忆，summary 永远停在 PENDING）。
        // V12：只有真正写入成功（OK/DEGRADED）的条目才进 summary_json.memories；
        // 被墓碑/去重拒写的条目不进摘要明细，避免"没写库却留在 JSON 里"的脏数据。
        int written = 0;
        List<DistillationResult.Memory> actuallyWritten = new ArrayList<>();
        Long sourceTurnId = turns.isEmpty() ? null : turns.get(turns.size() - 1).getId();
        for (DistillationResult.Memory m : accepted) {
            // 更正引用校验：模型只能覆盖"本次清单里确实存在"的旧 id；幻觉/越权 id 一律归 null，
            // 降级为普通新增（supersede 内部还有一次 DB 归属复核，双保险）。
            Long supersedesId = validateSupersedesId(m.getSupersedesId(), validExistingIds);
            if (m.getSupersedesId() != null && supersedesId == null) {
                log.warn("蒸馏更正引用不在候选清单，降级为新增：sessionId={} supersedesId={}",
                        sessionId, m.getSupersedesId());
            }
            // save 内部 finally 会清 TenantContext；每次调用前重建身份快照。
            TenantContext.set(tenantId, userId);
            var write = TurnTrace.current().child("MEMORY_WRITE", "写入长期记忆")
                    .attr("sourceSession", sessionId).attr("replacedId", supersedesId);
            LongTermMemoryService.WriteResult result;
            try (var scope = write.enter()) {
                result = memoryService.save(tenantId, userId, m.getContent(), "DISTILL",
                        sourceTurnId, sessionId, "MODEL_INFERRED", "GLOBAL", null, supersedesId);
            }
            write.attr("decision", result.name()).finish("OK", writeNote(result));
            // 恢复 save() 清理掉的上下文（循环后续还要用）
            TenantContext.set(tenantId, userId);
            if (result == LongTermMemoryService.WriteResult.OK
                    || result == LongTermMemoryService.WriteResult.DEGRADED) {
                written++;
                actuallyWritten.add(m);
                // 新条已落库才停用旧条：顺序保证"先有新事实、再撤旧事实"，中断也不会丢信息。
                // supersede 内部设/清身份，调用后重建供第 5 步 summary UPDATE 使用。
                if (supersedesId != null) {
                    var replace = TurnTrace.current().child("MEMORY_REPLACE", "处理旧记忆")
                            .attr("replacedId", supersedesId);
                    boolean changed = memoryService.supersede(supersedesId, tenantId, userId);
                    replace.finish(changed ? "OK" : "FAILED",
                            changed ? "已停用被替代的记忆" : "原条目已变更或不可用，未停用");
                    TenantContext.set(tenantId, userId);
                }
            } else {
                log.warn("蒸馏记忆写入返回 {}：sessionId={} kind={}", result, sessionId, m.getKind());
            }
        }
        memoriesWrittenCounter.increment(written);
        return actuallyWritten;
    }
}
