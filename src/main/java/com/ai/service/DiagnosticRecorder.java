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
     * 记录工具调用诊断节点（tasks 6.5）：把本轮所有 MCP 工具调用（含失败/被中断的）
     * 合并进 detail_json 的 {@code tools} 数组，与 guard 节点同一棵 JSON 树。
     *
     * <p>节点由 {@code ToolCallCollector} 从事件流采集（工具名/状态/耗时/入参/返回摘要），
     * 入参返回摘要已在采集侧截断；本方法对字符串字段再过一遍 PII 打码（spec 6.5 判据：
     * 落库的入参返回必须已脱敏——采集侧截断不等于打码）。
     *
     * <p>幂等语义：重复调用以最后一次为准（tools 数组整体覆盖），轮次收口只调一次，
     * 属防御性重入保护。
     *
     * @param turnId 轮次 ID
     * @param nodes  采集器 flush 出的工具节点列表（可为空，空则不写）
     * @return true 写入成功；false 写入失败（已记 error，调用方无需处理）
     */
    public boolean recordToolNodes(long turnId, java.util.List<java.util.Map<String, Object>> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return true;
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            // 按 turn_id 列回查（同 recordGuardNode 的教训：主键是自增 id，不能 getById(turnId)）
            TurnDiagnostic d = findByTurnId(turnId);
            boolean isNew = false;
            if (d == null) {
                d = new TurnDiagnostic();
                d.setTurnId(turnId);
                d.setStatus("RUNNING");
                d.setCreatedAt(now);
                isNew = true;
            }
            ObjectNode root = parseRoot(d.getDetailJson());
            ArrayNode tools = root.putArray("tools");
            for (java.util.Map<String, Object> node : nodes) {
                ObjectNode t = tools.addObject();
                for (java.util.Map.Entry<String, Object> e : node.entrySet()) {
                    Object v = e.getValue();
                    if (v == null) {
                        t.putNull(e.getKey());
                    } else if (v instanceof Integer i) {
                        t.put(e.getKey(), i.intValue());
                    } else if (v instanceof Long l) {
                        t.put(e.getKey(), l.longValue());
                    } else if (v instanceof Double db) {
                        t.put(e.getKey(), db.doubleValue());
                    } else if (v instanceof Float f) {
                        t.put(e.getKey(), f.floatValue());
                    } else {
                        // 字符串字段（args/result/tool/state）统一打码：工具入参/返回可能含手机号等 PII
                        t.put(e.getKey(), PiiPatterns.mask(String.valueOf(v)));
                    }
                }
            }
            // 同 recordGuardNode 第 83 行口径：改写后的 root 必须显式回写 detail_json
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
            log.error("工具诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 混合轮 SUBTASK 诊断层级落库（R3 tasks 5.5，spec「诊断树 SHALL 包含 ROUTE 节点
     * 与 SUBTASK 父子节点，工具调用 SHALL 挂在所属 SUBTASK 下」）。
     *
     * <p><b>写入口串行化（无竞态设计）</b>：本方法只在轮次执行线程（join 汇合后）调用，
     * 不在分支线程并发写——分支线程只攒内存结果（SubtaskOutcome + 工具节点列表），
     * 诊断写入由主执行线程收口。detail_json 是单行 JSON，读-合并-写非原子，
     * 并行分支各写会互相覆盖（{@link #recordToolNodes} 的 putArray 是替换语义）。
     *
     * <p>JSON 结构（spec design §7）：
     * <pre>
     * "subtasks": [
     *   { "tag": "ORDER", "label": "订单查询", "status": "success",
     *     "elapsedMs": 3200, "failure": null,
     *     "tools": [ { 工具节点字段（name/state/elapsedMs/args/result…） } ] }
     * ]
     * </pre>
     *
     * <p>PII 口径：工具节点字符串字段在 {@link #recordToolNodes} 同一截断+打码规则下由
     * 本方法再过一遍 {@code PiiPatterns.mask}（recordToolNodes 的打码循环复用到此处）
     * ——观察数据先脱敏再落库是全表红线。
     *
     * <p><b>并行阶段时间口径（spec observability-baseline）</b>：{@code wallClockMs} 是各分支
     * 墙钟区间的并集（用户实际等待），写入 {@code total_ms} 列；{@code cumulativeMs} 是各分支
     * 区间长度之和（总计算量），写入 detail_json 的 {@code timing} 节点。两者由
     * {@link com.ai.agent.IntervalUnion} 在编排器收口时算好传入——本方法只负责落库，
     * 不重复计算（单一口径，避免两处算法漂移）。观测字段写失败不影响轮次终态。
     *
     * @param turnId       轮次 ID
     * @param tenantId     租户 ID
     * @param sessionId    会话 ID
     * @param userId       用户 ID
     * @param branches     分支结果列表（与标签同序；每个分支含状态/答复/工具节点）
     * @param wallClockMs  分支墙钟区间并集（毫秒，写 total_ms）
     * @param cumulativeMs 分支区间累计和（毫秒，写 timing 节点）
     * @return true 写入成功
     */
    public boolean recordSubtasks(long turnId, Long tenantId, Long sessionId, String userId,
                                  java.util.List<com.ai.agent.MixedIntentOrchestrator.BranchRecord> branches,
                                  long wallClockMs, long cumulativeMs) {
        try {
            LocalDateTime now = LocalDateTime.now();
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
            // 时间口径落库（spec 并行阶段）：墙钟并集进 total_ms 列（DDL 注释即此语义），
            // 累计和进 detail_json.timing——两者并存，排障时可对照"等待多久 / 烧了多少计算"
            d.setTotalMs(wallClockMs);
            ObjectNode timing = root.putObject("timing");
            timing.put("wallClockMs", wallClockMs);
            timing.put("cumulativeMs", cumulativeMs);

            ArrayNode subtasks = root.putArray("subtasks");
            for (com.ai.agent.MixedIntentOrchestrator.BranchRecord branch : branches) {
                ObjectNode st = subtasks.addObject();
                st.put("tag", branch.tag());
                st.put("label", com.ai.agent.MixedIntentOrchestrator.labelFor(branch.tag()));
                st.put("status", branch.status());
                st.put("elapsedMs", branch.elapsedMs());
                st.put("answerPreview", maskAndTruncate(branch.answer() == null ? "" : branch.answer()));
                if (branch.failure() != null) {
                    st.put("failure", branch.failure());
                }
                // 该分支的工具节点挂在 SUBTASK 下（spec：TOOL 挂所属 SUBTASK）
                if (branch.tools() != null && !branch.tools().isEmpty()) {
                    ArrayNode tools = st.putArray("tools");
                    for (java.util.Map<String, Object> node : branch.tools()) {
                        ObjectNode t = tools.addObject();
                        for (java.util.Map.Entry<String, Object> e : node.entrySet()) {
                            Object v = e.getValue();
                            if (v == null) {
                                t.putNull(e.getKey());
                            } else if (v instanceof Integer i) {
                                t.put(e.getKey(), i.intValue());
                            } else if (v instanceof Long l) {
                                t.put(e.getKey(), l.longValue());
                            } else if (v instanceof Double db) {
                                t.put(e.getKey(), db.doubleValue());
                            } else if (v instanceof Float f) {
                                t.put(e.getKey(), f.floatValue());
                            } else {
                                // 字符串字段（args/result/tool/state）统一打码（同 recordToolNodes 口径）
                                t.put(e.getKey(), PiiPatterns.mask(String.valueOf(v)));
                            }
                        }
                    }
                }
            }
            // 同 recordGuardNode 第 83 行口径：改写后的 root 必须显式回写 detail_json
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
            log.error("SUBTASK 诊断层级落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 通用诊断节点写入（R3 意图路由 INTENT / INTENT_CTX 节点载体）。
     *
     * <p>与 {@link #recordGuardNode} 同一棵 detail_json 树、同一套读-合并-写语义；
     * 节点内容由调用方通过 mutator 构建（意图层只关心字段，不重复 JSON 样板）。
     * 观测数据，失败只记日志，不阻断轮次。
     *
     * @param turnId    轮次 ID
     * @param tenantId  租户 ID
     * @param sessionId 会话 ID
     * @param userId    用户 ID
     * @param mutator   节点构建函数：入参是 detail_json 根节点，调用方在其上 put 子树
     * @return true 写入成功；false 写入失败（已记日志，调用方无需处理）
     */
    public boolean recordNode(long turnId, Long tenantId, Long sessionId, String userId,
                              java.util.function.Consumer<ObjectNode> mutator) {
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
            // 调用方在根节点上构建自己的子树（intent / intent_ctx / route 等）
            mutator.accept(root);
            // 改写后的 root 必须显式回写 detail_json（同第 83 行口径，漏掉会静默丢失）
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
            log.error("诊断节点落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 记录 token 用量节点（tasks 3.4）：把本轮 token 汇总与每次调用明细合并进
     * detail_json 的 {@code usage} 节点，与 guard/tools/subtasks 同一棵 JSON 树。
     *
     * <p><b>双写口径</b>：本方法写<b>明细</b>（usage.calls[] 每次模型调用一条），
     * turn 表四列写<b>汇总</b>（input/output/total/calls）——两者在轮次收口同一处调用、
     * 数值同源（都来自 Redis 轮账本快照），V1 验证会对账一致。缺一不可：
     * 列供前端展示与 SQL 对账，明细供排障核对供应商账单。
     *
     * <p>读-合并-写语义与 {@link #recordGuardNode} 一致：不覆盖既有节点。观测数据，
     * 写失败只记 error、不回滚轮次终态。
     *
     * @param turnId   轮次 ID
     * @param input    本轮输入 token 合计
     * @param output   本轮输出 token 合计
     * @param total    本轮合计 token
     * @param calls    每次调用的明细 JSON 字符串列表（来自轮账本 LIST）
     * @return true 写入成功；false 写入失败（已记日志，调用方无需处理）
     */
    public boolean recordUsage(long turnId, int input, int output, int total,
                               java.util.List<String> calls) {
        try {
            LocalDateTime now = LocalDateTime.now();
            TurnDiagnostic d = findByTurnId(turnId);
            boolean isNew = false;
            if (d == null) {
                d = new TurnDiagnostic();
                d.setTurnId(turnId);
                d.setStatus("RUNNING");
                d.setCreatedAt(now);
                isNew = true;
            }
            ObjectNode root = parseRoot(d.getDetailJson());
            ObjectNode usage = root.putObject("usage");
            ObjectNode totals = usage.putObject("total");
            totals.put("input", input);
            totals.put("output", output);
            totals.put("total", total);
            ArrayNode callArray = usage.putArray("calls");
            if (calls != null) {
                for (String detail : calls) {
                    // 明细由采集侧拼成固定结构（无 PII），坏 JSON 按原始字符串落，不让单条脏数据毁整棵树
                    if (detail == null || detail.isBlank()) {
                        continue;
                    }
                    try {
                        callArray.add(objectMapper.readTree(detail));
                    } catch (Exception parseErr) {
                        ObjectNode bad = callArray.addObject();
                        bad.put("raw", PiiPatterns.mask(detail));
                    }
                }
            }
            d.setDetailJson(objectMapper.writeValueAsString(root));
            d.setUpdatedAt(now);
            if (isNew) {
                diagnosticRepository.save(d);
            } else {
                diagnosticRepository.updateById(d);
            }
            return true;
        } catch (Exception e) {
            log.error("token 用量诊断节点落库失败（不影响轮次）：turnId={} err={}",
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
