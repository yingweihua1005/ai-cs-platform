package com.ai.service;

import com.ai.common.PiiPatterns;
import com.ai.entity.TurnDiagnostic;
import com.ai.guard.GuardAction;
import com.ai.guard.GuardDecision;
import com.ai.guard.GuardHit;
import com.ai.repository.TurnDiagnosticRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 轮次诊断记录器：turn_diagnostic 表的最小写入方（tasks §5.6，spec 5.1/5.2 判据载体）。
 *
 * <p><b>与 §8 可观测组的关系</b>：本类只建「读-合并-写 guard 节点」的最小入口；
 * §8 将来扩展为全链路采集器（模型 span、工具 span、耗时）时复用同一入口与同一张表，
 * 不改表结构。guard 节点是这张表目前的唯一写入内容。
 *
 * <p><b>归属说明</b>：放在 service 层是因为 ArchUnit 门禁只允许 service 依赖 repository
 * （D-G-4）；守卫纯逻辑（com.ai.guard）不带任何存储依赖，由本类在 service 层落库。
 *
 * <p><b>降级</b>：诊断是观测数据，落库失败只记 error 与返回 false，<b>绝不回滚轮次终态</b>——
 * 观测不阻断业务，与 4.2 收益守卫失败不阻断对话同理。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DiagnosticRecorder {

    private final TurnDiagnosticRepository diagnosticRepository;
    private final ObjectMapper objectMapper;

    /**
     * 记录守卫判定节点（每轮一次，PASS/SANITIZE/BLOCK 都记——判定分布本身是观测数据）。
     *
     * <p>turn_diagnostic 是 turn_id 唯一的单行 JSON 树：不存在则建行，存在则只在
     * detail_json 里覆盖 guard 节点、保留其它节点。user_message_masked 列在写入前
     * 打码并截断（spec 5.3 判据：落库的 PII 必须已掩码）。
     *
     * @param turnId         轮次 ID
     * @param tenantId       租户 ID
     * @param sessionId      会话 ID
     * @param userId         用户 ID
     * @param userMessageRaw 用户原文（本方法内打码，不落原文到诊断表）
     * @param guard          守卫决策（含动作/命中/复核/剥离/耗时）
     * @return true 写入成功；false 写入失败（已记 error，调用方无需处理）
     */
    public boolean recordGuardNode(long turnId, Long tenantId, Long sessionId, String userId,
                                   String userMessageRaw, GuardDecision guard) {
        try {
            LocalDateTime now = LocalDateTime.now();
            // 1) 读现有行（按 turn_id 列查——实体主键是自增 id，turn_id 是唯一键；
            //    E2E 实测：getById(turnId) 会错把 turnId 当主键查导致重复插入）
            TurnDiagnostic d = findByTurnId(turnId);
            boolean isNew = false;
            if (d == null) {
                d = new TurnDiagnostic();
                d.setTurnId(turnId);
                d.setTenantId(tenantId);
                d.setSessionId(sessionId);
                d.setUserId(userId);
                // 守卫节点在轮次 RUNNING 期写入（E2E 实测：status 列 NOT NULL 无默认值，
                // 留空触发 DataIntegrityViolation）；终态由 §8 采集器在轮次收口时回填
                d.setStatus("RUNNING");
                d.setCreatedAt(now);
                isNew = true;
            }

            // 2) user_message_masked：先打码再截断（列宽 512，防超长 SQL 报错）
            d.setUserMessageMasked(maskAndTruncate(userMessageRaw));

            // 3) 合并 detail_json 的 guard 节点：其它节点（§8 将来的模型/工具 span）不动
            ObjectNode root = parseRoot(d.getDetailJson());
            root.set("guard", buildGuardNode(guard));
            d.setDetailJson(objectMapper.writeValueAsString(root));
            d.setUpdatedAt(now);

            if (isNew) {
                diagnosticRepository.save(d);
            } else {
                diagnosticRepository.updateById(d);
            }
            return true;
        } catch (Exception e) {
            // 观测降级：不抛异常、不影响轮次终态，只留证据
            log.error("守卫诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 构造 guard 节点 JSON：动作 + 命中规则数组 + 复核结论（可空）+ 剥离数 + 耗时。
     *
     * <p>拦截轮的树里没有模型节点——这正是 spec 5.2「无主模型调用记录」的验证载体
     * （拦截发生在模型 span 产生之前）。
     *
     * @param guard 守卫决策
     * @return guard 节点
     */
    private ObjectNode buildGuardNode(GuardDecision guard) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("action", guard.getAction().name());
        // 命中规则数组：id + action，剥离复核等后续排障要看的就是"哪条规则说了什么"
        ArrayNode rules = node.putArray("rules");
        if (guard.getHits() != null) {
            for (GuardHit hit : guard.getHits()) {
                ObjectNode r = rules.addObject();
                r.put("id", hit.ruleId());
                r.put("action", hit.action().name());
            }
        }
        // 复核结论：未进复核时为 null（前端/排障语义："没有复核"而非"复核失败"）
        if (guard.getReview() != null) {
            ObjectNode review = node.putObject("review");
            review.put("verdict", guard.getReview().getVerdict());
            review.put("reason", guard.getReview().getReason());
            review.put("parsed", guard.getReview().isParsed());
            review.put("latencyMs", guard.getReview().getLatencyMs());
            review.put("model", guard.getReview().getModel());
            review.put("stage", guard.getReview().getStage());
        } else {
            node.putNull("review");
        }
        // 第二段·内容复核结论（D-GM-2）：null = 未发生；类目数组进 categories
        if (guard.getContentReview() != null) {
            ObjectNode contentReview = node.putObject("content_review");
            contentReview.put("verdict", guard.getContentReview().getVerdict());
            contentReview.put("reason", guard.getContentReview().getReason());
            contentReview.put("parsed", guard.getContentReview().isParsed());
            contentReview.put("latencyMs", guard.getContentReview().getLatencyMs());
            contentReview.put("model", guard.getContentReview().getModel());
            ArrayNode categories = contentReview.putArray("categories");
            for (String category : guard.getContentReview().getCategories()) {
                categories.add(category);
            }
        } else {
            node.putNull("content_review");
        }
        // 多轮复核窗口轮数（D-GM-4）：E2E 判据「诊断含 review_context_turns」的载体
        node.put("review_context_turns", guard.getReviewContextTurns());
        node.put("stripped", guard.getStrippedCount());
        node.put("totalMs", guard.getTotalMs());
        return node;
    }

    /**
     * 记录输出复检结果（守卫增强 D-GM-3，answer 落库前复检后调用）。
     *
     * <p>在 guard 节点内合并 output_recheck 子节点（读-合并-写同款）：
     * 记录复检动作、命中、内容复核结论与 output_blocked 标记——E2E 判据
     * 「output_blocked=true」的载体。观测数据，失败不阻断轮次。
     *
     * @param turnId         轮次 ID
     * @param tenantId       租户 ID
     * @param sessionId      会话 ID
     * @param userId         用户 ID
     * @param outputDecision 输出复检决策（decideOutput 的返回值）
     * @param answerPreview  原始 answer 打码摘要（进诊断，便于审计核对，不含未打码 PII）
     * @return true 写入成功；false 写入失败（已记 error，调用方无需处理）
     */
    public boolean recordOutputNode(long turnId, Long tenantId, Long sessionId, String userId,
                                    GuardDecision outputDecision, String answerPreview) {
        try {
            LocalDateTime now = LocalDateTime.now();
            // 按 turn_id 列回查（同 recordGuardNode 的教训：主键是自增 id，不能 getById(turnId)）
            TurnDiagnostic d = findByTurnId(turnId);
            boolean isNew = false;
            if (d == null) {
                d = new TurnDiagnostic();
                d.setTurnId(turnId);
                d.setTenantId(tenantId);
                d.setSessionId(sessionId);
                d.setUserId(userId);
                d.setStatus("RUNNING");
                d.setCreatedAt(now);
                isNew = true;
            }
            ObjectNode root = parseRoot(d.getDetailJson());
            // 取 guard 节点（不存在则新建，防先输出复检后守卫节点的异常时序丢数据）
            ObjectNode guardNode = root.has("guard") && root.get("guard").isObject()
                    ? (ObjectNode) root.get("guard") : root.putObject("guard");
            ObjectNode output = guardNode.putObject("output_recheck");
            output.put("action", outputDecision.getAction().name());
            output.put("output_blocked", outputDecision.getAction() == GuardAction.BLOCK);
            ArrayNode rules = output.putArray("rules");
            if (outputDecision.getHits() != null) {
                for (GuardHit hit : outputDecision.getHits()) {
                    ObjectNode r = rules.addObject();
                    r.put("id", hit.ruleId());
                    r.put("action", hit.action().name());
                    if (hit.category() != null) {
                        r.put("category", hit.category());
                    }
                }
            }
            if (outputDecision.getContentReview() != null) {
                output.put("content_review_verdict", outputDecision.getContentReview().getVerdict());
                output.put("content_review_parsed", outputDecision.getContentReview().isParsed());
            }
            output.put("latencyMs", outputDecision.getTotalMs());
            // answer 摘要：打码 + 截断（同 user_message 口径，不落未脱敏 PII）
            output.put("answer_preview", maskAndTruncate(answerPreview));
            // 关键：把改写后的 root 序列化回 detail_json 再落库——漏掉这行时 updateById
            // 会把旧 JSON 原样写回，output_recheck 只存在于内存对象里（E2E 实测静默丢失），
            // 与 recordGuardNode 第 83 行同一口径
            d.setDetailJson(objectMapper.writeValueAsString(root));
            d.setUpdatedAt(now);
            if (isNew) {
                diagnosticRepository.save(d);
            } else {
                diagnosticRepository.updateById(d);
            }
            return true;
        } catch (Exception e) {
            // 观测降级：不抛异常、不影响轮次终态，只留证据
            log.error("输出复检诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 按 turn_id 列查诊断行（实体主键是自增 id，{@code getById(turnId)} 语义错误——
     * E2E 实测会查不到已有行而走插入，撞 turn_id 唯一键 DuplicateKeyException）。
     *
     * @param turnId 轮次 ID
     * @return 诊断行；无则 null
     */
    private TurnDiagnostic findByTurnId(long turnId) {
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<TurnDiagnostic> w =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<TurnDiagnostic>()
                        .eq(TurnDiagnostic::getTurnId, turnId)
                        .last("LIMIT 1");
        java.util.List<TurnDiagnostic> rows = diagnosticRepository.list(w);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 解析已有 detail_json 为可变 JSON 树；空/坏数据按新树处理（不因历史脏数据失败）。
     *
     * @param detailJson 已有 JSON 串（可能为 null）
     * @return 可变对象节点
     */
    private ObjectNode parseRoot(String detailJson) {
        if (detailJson != null && !detailJson.isBlank()) {
            try {
                JsonNode parsed = objectMapper.readTree(detailJson);
                if (parsed != null && parsed.isObject()) {
                    return (ObjectNode) parsed;
                }
            } catch (Exception e) {
                // 历史数据损坏：丢弃旧树重建，观测数据宁可新起也不让轮次失败
                log.warn("诊断 detail_json 损坏，重建：{}", e.getClass().getSimpleName());
            }
        }
        return objectMapper.createObjectNode();
    }

    /**
     * 诊断表用打码 + 截断：PII 掩码在前、截断在后（掩码后的形态固定短于原文，先掩码不会超列）。
     *
     * @param raw 用户原文
     * @return 打码且 ≤500 字符的摘要（500 + 省略号 ≤ 512 列宽）
     */
    private String maskAndTruncate(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        // 先打码再截断：保证手机号等不会因为截断恰好完整出现在列里
        String masked = PiiPatterns.mask(raw);
        return masked.length() > 500 ? masked.substring(0, 500) + "…" : masked;
    }
}
