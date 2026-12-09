package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.PiiPatterns;
import com.ai.common.TenantContext;
import com.ai.common.TraceContext;
import com.ai.agent.HarnessAgentRuntime;
import com.ai.agent.MixedIntentOrchestrator;
import com.ai.agent.intent.IntentCategory;
import com.ai.agent.intent.IntentOrchestrationService;
import com.ai.agent.intent.IntentResult;
import com.ai.config.AiCsProperties;
import com.ai.dto.ModelCallResult;
import com.ai.dto.ModelMessage;
import com.ai.dto.TurnSubmitRequest;
import com.ai.dto.TurnSubmitResponse;
import com.ai.dto.TurnEvent;
import com.ai.entity.Session;
import com.ai.entity.Turn;
import com.ai.guard.GuardAction;
import com.ai.guard.GuardDecision;
import com.ai.guard.InputGuardService;
import com.ai.memory.RecalledIdsCodec;
import com.ai.repository.SessionRepository;
import com.ai.repository.TurnRepository;
import com.ai.service.DiagnosticRecorder;
import com.ai.service.GuardContextAssembler;
import com.ai.service.GuardWordLibraryService;
import com.ai.service.SessionLease;
import com.ai.service.TurnCancelService;
import com.ai.service.TokenUsageService;
import com.ai.service.TurnEventPublisher;
import com.ai.service.TurnRateLimiter;
import com.ai.service.TurnService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 轮次业务实现：把提交、限流、租约、异步模型执行、事件推送串成一条最小可用闭环（tasks 2.x）。
 *
 * <p><b>本版范围（最小可用功能）</b>：幂等提交 → 会话 → 限流/租约 → 异步调真实主模型流式 →
 * delta/终态事件推送 → DB 落终态。中断、诊断、工具调用、记忆、企微渠道属于后续组，
 * 本类预留扩展点但暂不实现，避免一次性铺开太多（用户要求分步体验）。
 *
 * <p><b>多实例语义</b>：
 * <ul>
 *   <li>幂等靠 DB 唯一键 uk(tenant_id, user_id, idempotency_key)，多实例并发插入只有一个成功；</li>
 *   <li>租约/限流/事件序号全在 Redis，跨实例共享；</li>
 *   <li>执行线程不依赖 ThreadLocal，身份在提交时快照成 {@link TenantContext.Identity} 显式传入。</li>
 * </ul>
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnServiceImpl implements TurnService {

    private final TurnRepository turnRepository;
    private final SessionRepository sessionRepository;
    private final TurnEventPublisher eventPublisher;
    private final SessionLease sessionLease;
    private final TurnRateLimiter rateLimiter;
    private final HarnessAgentRuntime agentRuntime;
    private final RecalledIdsCodec recalledIdsCodec;
    private final AiCsProperties properties;
    private final InputGuardService inputGuardService;
    private final DiagnosticRecorder diagnosticRecorder;
    /** 复核多轮上下文组装器（守卫增强 D-GM-4）：SUSPICIOUS 复核附带最近 N 轮摘要。 */
    private final GuardContextAssembler guardContextAssembler;
    /** 词库缓存服务（守卫增强 D-GM-5）：词条命中共表落库与指标（service 层职责）。 */
    private final GuardWordLibraryService guardWordLibraryService;
    /** 意图编排服务（R3）：守卫后、Runtime 前的意图路由层入口。 */
    private final IntentOrchestrationService intentOrchestrationService;
    /** 混合意图编排器（R3 tasks 5.x）：多标签轮并行分支执行与汇总。 */
    private final com.ai.agent.MixedIntentOrchestrator mixedOrchestrator;
    /** 领域 Agent 注册表（R3 tasks 5.x）：混合分支按标签路由领域 Agent。 */
    private final com.ai.agent.DomainAgentRegistry domainAgentRegistry;
    /** token 三层账本（tasks 3.4）：轮次收口读轮级快照写 turn 四列与诊断 usage 节点。 */
    private final TokenUsageService tokenUsageService;
    /** 轮次取消服务（tasks 2.10）：取消终态收口时清理 turn 级取消标志。 */
    private final TurnCancelService turnCancelService;

    @Qualifier("turnExecutor")
    private final ThreadPoolTaskExecutor turnExecutor;

    /** 轮次状态常量（与 design.md 一致）。 */
    private static final String ST_PENDING = "PENDING";
    private static final String ST_RUNNING = "RUNNING";
    private static final String ST_SUCCEEDED = "SUCCEEDED";
    private static final String ST_FAILED = "FAILED";
    private static final String ST_INTERRUPTED = "INTERRUPTED";

    /**
     * 提交轮次：校验身份 → 限流 → 幂等 → 会话 → 租约 → 落库 → 异步执行 → 立即返回 turnId。
     *
     * <p>身份只从 TenantContext 读（认证过滤器注入），不信任请求体里的身份字段。
     */
    @Override
    public TurnSubmitResponse submit(TurnSubmitRequest request) {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        Long tenantId = identity.getTenantId();
        String userId = identity.getUserId();

        // 1) 用户频率限流（Redis 共享计数）
        if (!rateLimiter.allowUser(tenantId, userId)) {
            throw new BizException(ErrorCode.RATE_LIMITED);
        }

        // 1.5) 用户日 token 额度（tasks 3.4）：准入层整轮拒绝，不拦截在途轮次。
        //      放在频率限流之后、幂等之前——被额度拒绝的轮次不落库、不调模型。
        tokenUsageService.enforceQuota(tenantId, userId);

        // 2) 幂等：同一 (tenant, user, idempotencyKey) 已存在则直接返回原 turnId，不重复执行
        Optional<Turn> existing = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery()
                .eq(Turn::getTenantId, tenantId)
                .eq(Turn::getUserId, userId)
                .eq(Turn::getIdempotencyKey, request.getIdempotencyKey()));
        if (existing.isPresent()) {
            log.info("幂等命中，返回既有轮次：turnId={} tenantId={}", existing.get().getId(), tenantId);
            return new TurnSubmitResponse(existing.get().getId(), existing.get().getSessionId(), existing.get().getStatus());
        }

        // 3) 会话：复用已有（校验归属）或新建
        Long sessionId = resolveSession(request.getSessionId(), tenantId, userId);

        // 4) 会话租约：同一会话同时只允许一个轮次执行（租约在异步线程里获取，见 execute）
        //    这里先做一次快速预检：若租约已被占用，立即拒绝，避免落库后又失败
        //    （真正的原子获取在执行线程，防止"检查后"被其他实例抢先）

        // 5) 租户并发配额
        if (!rateLimiter.acquireTenantSlot(tenantId)) {
            throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
        }

        // 6) 落库 PENDING 轮次（幂等唯一键兜底：并发下插入失败则回查）
        Turn turn = new Turn();
        turn.setTenantId(tenantId);
        turn.setSessionId(sessionId);
        turn.setUserId(userId);
        turn.setIdempotencyKey(request.getIdempotencyKey());
        turn.setUserMessage(request.getMessage());
        turn.setStatus(ST_PENDING);
        turn.setTraceId(TraceContext.currentTraceId());
        turn.setCreatedAt(LocalDateTime.now());
        turn.setUpdatedAt(LocalDateTime.now());
        try {
            turnRepository.save(turn);
        } catch (Exception e) {
            // 唯一键冲突 = 另一个实例刚插入同一幂等键，回查返回它的 turnId
            Optional<Turn> raced = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery()
                    .eq(Turn::getTenantId, tenantId)
                    .eq(Turn::getUserId, userId)
                    .eq(Turn::getIdempotencyKey, request.getIdempotencyKey()));
            if (raced.isPresent()) {
                rateLimiter.releaseTenantSlot(tenantId);
                return new TurnSubmitResponse(raced.get().getId(), raced.get().getSessionId(), raced.get().getStatus());
            }
            rateLimiter.releaseTenantSlot(tenantId);
            throw new BizException(ErrorCode.INTERNAL_ERROR, "轮次创建失败", e);
        }

        // 7) 提交异步执行（身份快照显式传入，不依赖 ThreadLocal）
        String traceId = TraceContext.currentTraceId();
        TenantContext.Identity snapshot = new TenantContext.Identity(tenantId, userId);
        try {
            turnExecutor.execute(() -> executeTurn(turn.getId(), snapshot, request.getMessage(), traceId, tenantId));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 执行池满：明确拒绝，回收配额并把轮次落失败终态，绝不静默丢弃
            rateLimiter.releaseTenantSlot(tenantId);
            failTurn(turn.getId(), tenantId, ErrorCode.CAPACITY_EXHAUSTED.getCode());
            throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
        }
        return new TurnSubmitResponse(turn.getId(), sessionId, ST_PENDING);
    }

    /**
     * 异步执行轮次：获取租约 → 改 RUNNING → 调真实模型流式 → 逐片推送 → 落终态 → 释放租约与配额。
     *
     * <p><b>finally 保证三条终态路径都收口</b>（tasks 2.9）：成功、失败、异常都落明确终态，
     * 并释放租约与租户配额，避免会话卡死。
     */
    @SuppressWarnings("PMD.MethodTooLongRule")
    private void executeTurn(long turnId, TenantContext.Identity identity, String message,
                             String traceId, Long tenantId) {
        String leaseToken = null;
        boolean slotHeld = true;
        try {
            // 恢复 traceId 到执行线程 MDC，保证异步日志能串起同一条链路
            TraceContext.setTraceId(traceId);

            // 恢复身份到执行线程 ThreadLocal：MyBatis-Plus 租户拦截器会自动给
            // getById/updateById 等所有 SQL 注入 tenant_id 条件。异步线程没有请求上下文，
            // 若不注入，拦截器会加 tenant_id=null 导致 getById 查不到（真实踩坑）。
            // 用提交时快照的 identity 显式恢复，finally 中 clear 保证线程池线程复用不串号。
            TenantContext.set(identity.getTenantId(), identity.getUserId());

            // 1) 原子获取会话租约（多实例只有一个成功）
            long sessionId = turnRepository.getById(turnId).getSessionId();
            Duration ttl = Duration.ofMillis(properties.getCapacity().getSessionLeaseTtlMs());
            leaseToken = sessionLease.tryAcquire(sessionId, ttl);
            if (leaseToken == null) {
                failTurn(turnId, tenantId, ErrorCode.SESSION_BUSY.getCode());
                return;
            }

            // 2) 标记 RUNNING 并推状态事件
            Turn running = turnRepository.getById(turnId);
            running.setStatus(ST_RUNNING);
            running.setUpdatedAt(LocalDateTime.now());
            turnRepository.updateById(running);
            eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_STATUS, ST_RUNNING);

            // 2.5) 输入守卫（tasks §5 + 守卫增强）：三级判定。守卫在执行线程内做——此时 turnId 已存在、
            //      TenantContext 已恢复（诊断落库需要租户身份），且不阻塞 HTTP 线程。
            //      多轮窗口（D-GM-4）：SUSPICIOUS 复核附带最近 N 轮摘要（组装在 service 层，
            //      guard 包收 DTO；查询失败组装器内部降级为空表）
            List<String> reviewContext = guardContextAssembler.assemble(sessionId, turnId);
            GuardDecision guard = inputGuardService.decide(message, reviewContext);
            diagnosticRecorder.recordGuardNode(turnId, tenantId, sessionId,
                    identity.getUserId(), message, guard);
            // 词条命中共表落库（守卫增强 D-GM-5）：跨实例聚合事实源；观测数据，失败不影响轮次
            guardWordLibraryService.recordHits(turnId, "INPUT", guard.getHits());
            if (guard.getAction() == GuardAction.BLOCK) {
                // 拦截终态（D-G-1 已拍板）：落 SUCCEEDED——轮次职责（安全处置）已完成；
                // 记 FAILED 会把攻击流量混进系统故障告警，且联动 fallbackText 兜底逻辑造成语义污染。
                // 全程不调主模型：诊断树里只有 guard 节点，无模型 span（spec 5.2 判据）。
                Turn blocked = turnRepository.getById(turnId);
                blocked.setStatus(ST_SUCCEEDED);
                blocked.setAnswer(properties.getGuard().getBlockText());
                blocked.setFinishedAt(LocalDateTime.now());
                blocked.setUpdatedAt(LocalDateTime.now());
                turnRepository.updateById(blocked);
                // 向用户推安全话术 + 带守卫标记的终态（前端/渠道可据 finishReason 区分拦截）
                eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_DELTA, properties.getGuard().getBlockText());
                eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                        "{\"status\":\"SUCCEEDED\",\"finishReason\":\"GUARD_BLOCKED\"}");
                log.info("守卫拦截终态：turnId={} action={} tenantId={}", turnId, guard.getAction(), tenantId);
                return;
            }
            // 2.6) 模型输入选择：SANITIZE 用净化文本（turn.user_message 已存原文，D-G-2 不受影响）
            String modelInput = guard.getAction() == GuardAction.SANITIZE
                    ? guard.getSanitizedText() : message;

            // 2.7) 意图路由层（R3，design §3 插入点：守卫后、Runtime 前）。
            //      总开关关闭时短路直通（行为逐字节回退 R1，spec「总开关关闭回退」判据）；
            //      寒暄短路命中时模板话术收口（无模型调用、无 MCP 调用）。
            String routedAgent = "main";
            String slotOrderNo = null;
            // 领域 Agent 直达引用（4.3）：非 null 时执行走 streamDomain
            com.ai.agent.intent.IntentOrchestrationService.RoutingDecision decision = null;
            if (Boolean.TRUE.equals(properties.getAgent().getMultiAgent().getEnabled())) {
                IntentOrchestrationService.Outcome outcome = intentOrchestrationService.resolve(
                        tenantId, sessionId, turnId, identity.getUserId(), modelInput);
                // 意图与槽位落库（spec「意图与槽位落库」：turn 行 intent/slot_order_no 可查）
                IntentResult intentResult = outcome.intent();
                slotOrderNo = intentResult.orderNo();
                if (outcome.chitchatShort()) {
                    // 寒暄短路终态：SUCCEEDED（轮次职责=模板答复已完成），不调模型
                    Turn shorted = turnRepository.getById(turnId);
                    shorted.setIntent(String.join(",", intentResult.tags()));
                    shorted.setRoutedAgent("main");
                    shorted.setSlotOrderNo(slotOrderNo);
                    shorted.setStatus(ST_SUCCEEDED);
                    shorted.setAnswer(outcome.chitchatReply());
                    shorted.setFinishedAt(LocalDateTime.now());
                    shorted.setUpdatedAt(LocalDateTime.now());
                    turnRepository.updateById(shorted);
                    eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_DELTA, outcome.chitchatReply());
                    eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                            "{\"status\":\"SUCCEEDED\",\"finishReason\":\"CHITCHAT_SHORTCUT\"}");
                    log.info("寒暄短路终态：turnId={} kind={}", turnId, outcome.chitchatKind());
                    return;
                }
                // 路由决策（tasks 4.2/4.3/4.4）：单标签直达领域 Agent / 主 Agent / 槽位门拦截
                decision = intentOrchestrationService.decideRoute(
                        tenantId, sessionId, turnId, identity.getUserId(), intentResult, modelInput);
                routedAgent = decision.routedAgent();
                if (decision.gateBlocked()) {
                    // 槽位门拦截终态（tasks 4.4）：不启动 Agent、不调 MCP、无模型调用——
                    // SUCCEEDED（轮次职责=澄清已完成），答复为确定性澄清话术
                    Turn gated = turnRepository.getById(turnId);
                    gated.setIntent(String.join(",", intentResult.tags()));
                    gated.setRoutedAgent(routedAgent);
                    gated.setSlotOrderNo(slotOrderNo);
                    gated.setStatus(ST_SUCCEEDED);
                    gated.setAnswer(decision.gateReply());
                    gated.setFinishedAt(LocalDateTime.now());
                    gated.setUpdatedAt(LocalDateTime.now());
                    turnRepository.updateById(gated);
                    eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_DELTA, decision.gateReply());
                    eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                            "{\"status\":\"SUCCEEDED\",\"finishReason\":\"ORDER_SLOT_GATE\"}");
                    log.info("槽位门澄清终态：turnId={} tag={}", turnId, intentResult.tags().get(0));
                    return;
                }
                // 意图结果落 turn 行（spec「意图与槽位落库」+ ROUTE 节点已由 decideRoute 记录）
                Turn intentTurn = turnRepository.getById(turnId);
                intentTurn.setIntent(String.join(",", intentResult.tags()));
                intentTurn.setRoutedAgent(routedAgent);
                intentTurn.setSlotOrderNo(slotOrderNo);
                intentTurn.setUpdatedAt(LocalDateTime.now());
                turnRepository.updateById(intentTurn);

                // ── 混合并行编排（R3 tasks 5.x，spec「混合意图并行编排」）──
                // 触发条件：混合开关开启 + 意图多标签。子开关关闭时 decision 为 mixed 占位
                // 决策，执行落到下方主 Agent 串行（R1 行为回退，spec「混合开关关闭退回单 Agent」）。
                if (intentResult.isMixed() && Boolean.TRUE.equals(
                        properties.getAgent().getMultiAgent().getMixedIntentEnabled())) {
                    executeMixedTurn(turnId, tenantId, sessionId, identity, modelInput, intentResult, traceId);
                    return;
                }
            }

            // 3) 调真实主模型：delta 回调 publishes SSE 事件（网关内部已含重试/降级/兜底）。
            //    4.3 领域直达：路由决策给出领域 Agent 时走 streamDomain（同一会话键空间，
            //    工具集=所绑 server 全量、领域话术、disableSubagents、maxIters=6）
            List<ModelMessage> messages = new ArrayList<>();
            messages.add(ModelMessage.user(modelInput));
            ModelCallResult result = decision != null && decision.domainAgent() != null
                    ? agentRuntime.streamDomain(decision.domainAgent(),
                            tenantId, identity.getUserId(), sessionId, turnId, messages,
                            delta -> eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_DELTA, delta))
                    : agentRuntime.streamPrimary(
                            tenantId, identity.getUserId(), sessionId, turnId, messages,
                            delta -> eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_DELTA, delta));

            // 4) 终态三分支（tasks 2.9 + 2.10）：CANCELLED=用户取消落 INTERRUPTED；
            //    FALLBACK=模型全耗尽落失败；否则成功。
            boolean cancelled = "CANCELLED".equals(result.getFinishReason());
            boolean success = !cancelled && !"FALLBACK".equals(result.getFinishReason());
            if (cancelled) {
                // 取消终态：不跑输出守卫复检（没有"新答复"要审），已上屏部分如实留档供审计。
                // 用独立的收口分支，避免污染正常成功/失败路径的 token 与诊断统计。
                Turn interrupted = turnRepository.getById(turnId);
                interrupted.setStatus(ST_INTERRUPTED);
                interrupted.setAnswer(result.getText() == null ? "" : result.getText());
                interrupted.setErrorReason("用户取消");
                interrupted.setFinishedAt(LocalDateTime.now());
                interrupted.setUpdatedAt(LocalDateTime.now());
                turnRepository.updateById(interrupted);
                eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                        "{\"status\":\"INTERRUPTED\",\"finishReason\":\"CANCELLED\"}");
                // 清理 turn 级取消标志：混合轮各分支已在 Runtime 注销句柄，这里统一删标志
                turnCancelService.clearCancel(turnId);
                log.info("轮次取消终态：turnId={} tenantId={}", turnId, tenantId);
                return;
            }
            // 输出复检（守卫增强 D-GM-3 拍板 A 案）：完整 answer 落库前过守卫——
            // 命中（泄露锚点/内容类目）替换安全话术；复检失败放行（观测语义，design §9）。
            // delta 已上屏内容不可撤回（D-GM-3 已知边界）：复检管落库/诊断/replay。
            String rawAnswer = success ? result.getText() : properties.getModel().getFallbackText();
            GuardDecision outputDecision = inputGuardService.decideOutput(rawAnswer);
            String finalAnswer;
            if (outputDecision.getAction() == GuardAction.BLOCK) {
                // 输出违规：落库与终态事件用安全话术（delta 流里已上屏的违规片段如实存在，
                // 由诊断 output_recheck 记录差异供审计）
                finalAnswer = properties.getGuard().getBlockText();
            } else {
                finalAnswer = PiiPatterns.mask(rawAnswer);
            }
            diagnosticRecorder.recordOutputNode(turnId, tenantId, sessionId,
                    identity.getUserId(), outputDecision, rawAnswer);
            // 输出侧词条命中共表（hitSide=OUTPUT，与输入侧区分统计）
            guardWordLibraryService.recordHits(turnId, "OUTPUT", outputDecision.getHits());
            Turn done = turnRepository.getById(turnId);
            done.setStatus(success ? ST_SUCCEEDED : ST_FAILED);
            // 输出侧落库：复检通过后打码（守卫增强后口径 = 复检 → 打码 → 落库，design §7）
            done.setAnswer(finalAnswer);
            done.setRecalledMemoryIds(recalledIdsCodec.encode(result.getRecalledMemoryIds()));
            if (!success) {
                done.setErrorReason("模型降级失败，已推送兜底话术");
            }
            // token 计量（tasks 3.4）：从 Redis 轮账本读快照，一次写入 turn 四列（前端展示 +
            // 平台对账事实源）；同收口点把每次调用明细写进 detail_json.usage.calls[]。
            // 两者数值同源，账本读失败返回全 0（不因观测数据让终态落库失败）。
            TokenUsageService.UsageSnapshot usage = tokenUsageService.snapshot(turnId);
            done.setInputTokens(usage.inputTokens());
            done.setOutputTokens(usage.outputTokens());
            done.setTotalTokens(usage.totalTokens());
            done.setModelCalls(usage.modelCalls());
            diagnosticRecorder.recordUsage(turnId, usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.callDetails());
            log.info("轮次 token 汇总：turnId={} input={} output={} total={} calls={}",
                    turnId, usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.modelCalls());
            done.setFinishedAt(LocalDateTime.now());
            done.setUpdatedAt(LocalDateTime.now());
            turnRepository.updateById(done);

            String terminalPayload = String.format("{\"status\":\"%s\",\"finishReason\":\"%s\"}",
                    done.getStatus(), result.getFinishReason() == null ? "" : result.getFinishReason());
            eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL, terminalPayload);
            log.info("轮次终态：turnId={} status={} tenantId={}", turnId, done.getStatus(), tenantId);
        } catch (Exception e) {
            log.error("轮次执行异常：turnId={} err={}", turnId, e.getClass().getSimpleName(), e);
            failTurn(turnId, tenantId, ErrorCode.INTERNAL_ERROR.getCode());
        } finally {
            // 5) 无论如何释放租约与配额（TTL 是二次兜底）
            if (leaseToken != null) {
                sessionLease.release(turnRepository.getById(turnId).getSessionId(), leaseToken);
            }
            if (slotHeld) {
                rateLimiter.releaseTenantSlot(tenantId);
            }
            TraceContext.clear();
            TenantContext.clear();
        }
    }

    /**
     * 混合并行编排执行（R3 tasks 5.1~5.5，spec「混合意图并行编排」）：
     * MixedIntentOrchestrator 并行跑全部分支 → 模板汇总 → 输出守卫汇总点一次 →
     * 统一 final 事件收口（子任务期间无 delta，spec「流式语义」）。
     *
     * <p><b>分支执行体</b>：非 GENERAL 走领域 Agent（streamDomain），GENERAL 走主 Agent
     * （streamPrimary）——都带 focusHint（「你只负责其中一项」系统前缀，对齐旧平台），
     * 分支会话键 {@code sessionId:mix:{tag}} 隔离并行写者（RedisAgentStateStore 的
     * list 保存是读长度→增量 append，共享键会互相覆盖+消息重复污染主上下文）。
     *
     * <p><b>身份恢复</b>：分支跑在编排器虚拟线程上，TenantContext/TraceContext 不可达——
     * 诊断写库（MyBatis-Plus 租户拦截器）与日志 MDC 都需要显式恢复，finally 清理。
     * 分支内工具节点经 toolNodeSink 攒到 BranchRecord，join 汇合后由本方法串行落
     * SUBTASK 诊断（detail_json 读-合并-写非原子，分支线程并发写会互相覆盖）。
     *
     * <p><b>输出守卫一次</b>（spec「输出守卫 SHALL 只在汇总点执行一次」）：只对汇总文本
     * 执行 decideOutput，分支内不执行——守卫指标不翻倍、打码口径统一。
     *
     * @param turnId       轮次 ID
     * @param tenantId     租户 ID
     * @param sessionId    会话 ID
     * @param identity     提交时身份快照（分支线程恢复用）
     * @param modelInput   守卫后的用户消息
     * @param intentResult 意图结果（多标签）
     * @param traceId      提交时快照的 traceId（分支线程 MDC 恢复用）
     */
    @SuppressWarnings("PMD.MethodTooLongRule")
    private void executeMixedTurn(long turnId, Long tenantId, long sessionId,
                                  TenantContext.Identity identity, String modelInput,
                                  IntentResult intentResult, String traceId) {
        // 分支工具节点容器：tag → 该分支的工具节点（toolSink 回调攒入，join 后统一落库）
        java.util.Map<String, List<java.util.Map<String, Object>>> branchTools =
                new java.util.concurrent.ConcurrentHashMap<>();

        MixedIntentOrchestrator.SubtaskExecutor executor = tag -> {
            // 分支线程身份恢复：诊断/日志依赖 ThreadLocal，虚拟线程不复用请求上下文；
            // traceId 一并恢复，分支日志可串回同一条链路
            TraceContext.setTraceId(traceId);
            TenantContext.set(identity.getTenantId(), identity.getUserId());
            try {
                // focusHint（对齐旧平台）：告知分支只负责一项，防跨域回答与重复
                String payload = "【系统提示：本轮识别到多个诉求，你只负责「"
                        + MixedIntentOrchestrator.labelFor(tag) + "」这一项；其他事项由别的专员并行处理，"
                        + "不要重复回答或编造其他领域的数据。若原句没有与你负责领域相关的可答信息，"
                        + "只回答「该项暂未查到结果」即可】\n" + modelInput;
                List<ModelMessage> msgs = new ArrayList<>();
                msgs.add(ModelMessage.user(payload));
                String branchSessionKey = sessionId + ":mix:" + tag;
                List<java.util.Map<String, Object>> sinkTarget = new java.util.ArrayList<>();
                com.ai.dto.ModelCallResult r;
                if (IntentCategory.isReserved(tag)) {
                    r = agentRuntime.streamPrimary(tenantId, identity.getUserId(), branchSessionKey,
                            turnId, msgs, piece -> { }, sinkTarget::addAll);
                } else {
                    io.agentscope.harness.agent.HarnessAgent domain =
                            domainAgentRegistry.byTag(tag);
                    if (domain == null) {
                        // 标签无领域映射（配置缺口）：按失败分支降级，不冒充成功
                        throw new IllegalStateException("标签 " + tag + " 无领域 Agent 映射");
                    }
                    r = agentRuntime.streamDomain(domain, tenantId, identity.getUserId(), branchSessionKey,
                            turnId, msgs, piece -> { }, sinkTarget::addAll);
                }
                // 工具节点攒入分支容器（延迟到 join 后统一落 SUBTASK 下）
                if (!sinkTarget.isEmpty()) {
                    branchTools.computeIfAbsent(tag, k -> new java.util.ArrayList<>()).addAll(sinkTarget);
                }
                return r.getText();
            } finally {
                TraceContext.clear();
                TenantContext.clear();
            }
        };

        // 分支事件观察者：subtask_started/finished 落 turn_event（DB+Pub/Sub 双通道）。
        // 事件发布走 Redis INCR（全局序号）+ DB 落库，不依赖 ThreadLocal——虚拟线程安全。
        MixedIntentOrchestrator.SubtaskObserver observer = new MixedIntentOrchestrator.SubtaskObserver() {
            @Override
            public void onStart(String tag) {
                eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_SUBTASK_STARTED,
                        String.format("{\"intent\":\"%s\",\"label\":\"%s\",\"agent\":\"%s\"}",
                                tag, MixedIntentOrchestrator.labelFor(tag),
                                IntentCategory.isReserved(tag) ? "main"
                                        : String.valueOf(domainAgentRegistry.domainIdForTag(tag))));
            }

            @Override
            public void onFinish(MixedIntentOrchestrator.SubtaskOutcome outcome) {
                eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_SUBTASK_FINISHED,
                        String.format("{\"intent\":\"%s\",\"status\":\"%s\",\"elapsedMs\":%d%s}",
                                outcome.tag(), MixedIntentOrchestrator.statusOf(outcome),
                                outcome.elapsedMs(),
                                outcome.failure() == null ? "" : ",\"failure\":\"" + outcome.failure() + "\""));
            }
        };

        // 并行执行全部分支（编排器内含超时/降级/截断/指标，永不抛异常）
        MixedIntentOrchestrator.MergeResult merged =
                mixedOrchestrator.orchestrate(intentResult, modelInput, executor, observer);

        // tasks 2.10：混合轮取消——各分支的 SDK 中断由 RunningTurnRegistry 在广播到达时触发，
        // 这里在 join 汇合后查 turn 级标志：已取消则整轮落 INTERRUPTED（一轮一个终态），
        // 不再走 SUCCEEDED 汇总收口。诊断子任务节点照常落库（失败/被中断证据不丢）。
        if (turnCancelService.isCancelled(turnId)) {
            List<MixedIntentOrchestrator.BranchRecord> records = new ArrayList<>();
            for (MixedIntentOrchestrator.SubtaskOutcome o : merged.outcomes()) {
                records.add(new MixedIntentOrchestrator.BranchRecord(
                        o.tag(), MixedIntentOrchestrator.statusOf(o), o.elapsedMs(),
                        o.answer(), o.failure(), branchTools.get(o.tag())));
            }
            diagnosticRecorder.recordSubtasks(turnId, tenantId, sessionId,
                    identity.getUserId(), records, merged.wallClockMs(), merged.cumulativeMs());
            Turn interrupted = turnRepository.getById(turnId);
            interrupted.setStatus(ST_INTERRUPTED);
            interrupted.setAnswer("");
            interrupted.setErrorReason("用户取消");
            interrupted.setFinishedAt(LocalDateTime.now());
            interrupted.setUpdatedAt(LocalDateTime.now());
            turnRepository.updateById(interrupted);
            eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                    "{\"status\":\"INTERRUPTED\",\"finishReason\":\"CANCELLED\"}");
            turnCancelService.clearCancel(turnId);
            log.info("混合轮取消终态：turnId={} tenantId={} 分支数={}", turnId, tenantId, merged.outcomes().size());
            return;
        }

        // join 汇合后串行落 SUBTASK 诊断层级（TOOL 挂所属分支下，spec 5.5）
        List<MixedIntentOrchestrator.BranchRecord> records = new ArrayList<>();
        for (MixedIntentOrchestrator.SubtaskOutcome o : merged.outcomes()) {
            records.add(new MixedIntentOrchestrator.BranchRecord(
                    o.tag(), MixedIntentOrchestrator.statusOf(o), o.elapsedMs(),
                    o.answer(), o.failure(), branchTools.get(o.tag())));
        }
        // 时间口径：墙钟并集写 total_ms、累计和写 timing 节点（spec 并行阶段时间口径）
        diagnosticRecorder.recordSubtasks(turnId, tenantId, sessionId,
                identity.getUserId(), records, merged.wallClockMs(), merged.cumulativeMs());

        // 汇总文本输出守卫：只在汇总点执行一次（spec「输出守卫单次执行」）
        GuardDecision outputDecision = inputGuardService.decideOutput(merged.answer());
        String finalAnswer = outputDecision.getAction() == GuardAction.BLOCK
                ? properties.getGuard().getBlockText() : PiiPatterns.mask(merged.answer());
        diagnosticRecorder.recordOutputNode(turnId, tenantId, sessionId,
                identity.getUserId(), outputDecision, merged.answer());
        guardWordLibraryService.recordHits(turnId, "OUTPUT", outputDecision.getHits());

        // 轮次终态：混合轮全部降级也按 SUCCEEDED 收口（答复=降级话术集合，语义已交付）；
        // turn 行 routed_agent 已在意图落库时写 mixed
        Turn done = turnRepository.getById(turnId);
        done.setStatus(ST_SUCCEEDED);
        done.setAnswer(finalAnswer);
        // token 计量（tasks 3.4）：混合轮各分支按同一 turnId 累加到 Redis 轮账本，
        // 在 join 汇合后的收口点读一次快照写 turn 四列 + 诊断 usage（数值同源）。
        TokenUsageService.UsageSnapshot usage = tokenUsageService.snapshot(turnId);
        done.setInputTokens(usage.inputTokens());
        done.setOutputTokens(usage.outputTokens());
        done.setTotalTokens(usage.totalTokens());
        done.setModelCalls(usage.modelCalls());
        diagnosticRecorder.recordUsage(turnId, usage.inputTokens(), usage.outputTokens(),
                usage.totalTokens(), usage.callDetails());
        log.info("混合轮 token 汇总：turnId={} input={} output={} total={} calls={}",
                turnId, usage.inputTokens(), usage.outputTokens(),
                usage.totalTokens(), usage.modelCalls());
        done.setFinishedAt(LocalDateTime.now());
        done.setUpdatedAt(LocalDateTime.now());
        turnRepository.updateById(done);

        // 子任务期间无 delta，汇总完成统一推 final（spec「流式语义」）
        eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_FINAL, finalAnswer);
        eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                String.format("{\"status\":\"SUCCEEDED\",\"finishReason\":\"%s\"}",
                        merged.allFailed() ? "MIXED_ALL_DEGRADED" : "MIXED_MERGED"));
        log.info("混合轮终态：turnId={} 分支 {}/{} 成功 汇总 {} 字",
                turnId, merged.succeeded(), merged.succeeded() + merged.failed(), finalAnswer.length());
    }

    /** 统一失败收口：落 FAILED 终态 + 推兜底话术与终态事件。 */
    private void failTurn(long turnId, Long tenantId, String reason) {
        try {
            Turn t = turnRepository.getById(turnId);
            if (t == null) {
                return;
            }
            t.setStatus(ST_FAILED);
            t.setErrorReason(reason);
            t.setAnswer(properties.getModel().getFallbackText());
            t.setFinishedAt(LocalDateTime.now());
            t.setUpdatedAt(LocalDateTime.now());
            turnRepository.updateById(t);
            eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_DELTA, properties.getModel().getFallbackText());
            eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_TERMINAL,
                    String.format("{\"status\":\"FAILED\",\"reason\":\"%s\"}", reason));
        } catch (Exception e) {
            log.error("失败收口自身出错：turnId={}", turnId, e);
        }
    }

    /** 会话归属校验：传入则校验属于当前租户+用户，否则按 404 拒绝；不传则新建。 */
    private Long resolveSession(Long sessionId, Long tenantId, String userId) {
        if (sessionId == null) {
            Session s = new Session();
            s.setTenantId(tenantId);
            s.setUserId(userId);
            s.setTitle("新会话");
            s.setStatus("ACTIVE");
            s.setCreatedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            sessionRepository.save(s);
            return s.getId();
        }
        Session s = sessionRepository.getById(sessionId);
        // 跨租户/跨用户访问一律 404，避免泄漏资源存在性
        if (s == null || !tenantId.equals(s.getTenantId()) || !userId.equals(s.getUserId())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return sessionId;
    }
}
