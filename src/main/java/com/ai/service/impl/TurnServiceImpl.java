package com.ai.service.impl;

import com.ai.diagnostic.TurnTrace;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.PiiPatterns;
import com.ai.common.TenantContext;
import com.ai.common.TraceContext;
import com.ai.agent.HarnessAgentRuntime;
import com.ai.agent.intent.v2.RouteCoordinator;
import com.ai.agent.intent.v2.RouteRun;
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
    private static final String RESERVED_PREFIX = "aqp1-";
    private static final String SLOT_ACQUIRE = "acquire";
    private static final String SLOT_RENEW = "renew";


    private final com.ai.service.TurnCompletion completion;
    private final TurnRepository turnRepository;
    private final com.ai.service.EvaluationService evaluation;
    private final RouteCoordinator routeCoordinator;
    private final SessionRepository sessionRepository;
    private final TurnEventPublisher eventPublisher;
    private final SessionLease sessionLease;
    private final TurnRateLimiter rateLimiter;
    private final HarnessAgentRuntime agentRuntime;
    private final com.ai.service.RuntimeVersionService runtimeVersions;
    private final RecalledIdsCodec recalledIdsCodec;
    private final AiCsProperties properties;
    private final InputGuardService inputGuardService;
    private final DiagnosticRecorder diagnosticRecorder;
    /** 复核多轮上下文组装器（守卫增强 D-GM-4）：SUSPICIOUS 复核附带最近 N 轮摘要。 */
    private final GuardContextAssembler guardContextAssembler;
    /** 词库缓存服务（守卫增强 D-GM-5）：词条命中共表落库与指标（service 层职责）。 */
    private final GuardWordLibraryService guardWordLibraryService;
    /** token 三层账本（tasks 3.4）：轮次收口读轮级快照写 turn 四列与诊断 usage 节点。 */
    private final TokenUsageService tokenUsageService;
    /** 轮次取消服务（tasks 2.10）：取消终态收口时清理 turn 级取消标志。 */
    private final TurnCancelService turnCancelService;
    /** 知识检索诊断收集器（R2 D-R2-6）：工具线程入队、链路层轮次收口统一写 DB。 */
    private final com.ai.knowledge.KnowledgeDiagnostics knowledgeDiagnostics;

    @Qualifier("turnExecutor")
    private final ThreadPoolTaskExecutor turnExecutor;

    /** 评测积压不能占用正常问答的工作线程和队列。 */
    @Qualifier("evaluationExecutor")
    private final ThreadPoolTaskExecutor evaluationExecutor;

    /** 轮次状态常量（与 design.md 一致）。 */
    private static final String ST_PENDING = "PENDING";
    private static final String ST_RUNNING = "RUNNING";
    private static final String ST_SUCCEEDED = "SUCCEEDED";
    private static final String ST_FAILED = "FAILED";
    private static final String SHUTDOWN = "SHUTDOWN";
    private static final String ST_INTERRUPTED = "INTERRUPTED";

    /**
     * 提交轮次：校验身份 → 限流 → 幂等 → 会话 → 租约 → 落库 → 异步执行 → 立即返回 turnId。
     *
     * <p>身份只从 TenantContext 读（认证过滤器注入），不信任请求体里的身份字段。
     */
    @Override
    public TurnSubmitResponse submit(TurnSubmitRequest request) {
        if (properties.getEvaluation().reserved(TenantContext.currentTenantId())
                || request.getIdempotencyKey().startsWith(RESERVED_PREFIX)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return submitEvaluation(request, null);
    }

    /** 普通提交即时派发，评测提交延迟至试次事务提交成功。 */
    @Override
    public TurnSubmitResponse submitEvaluation(TurnSubmitRequest request,
            com.ai.service.EvaluationService.Admission admission) {
        long acceptedNanos = System.nanoTime();
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        Long tenantId = identity.getTenantId();
        String userId = identity.getUserId();

        // 评测提交必须来自已验签受理流程，任何通道错配都在创建会话前拒绝。
        var channel = properties.getEvaluation();
        if (admission == null ? channel.reserved(tenantId) : !channel.accepts(tenantId, userId)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }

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
        if (!rateLimiter.slot(tenantId, sessionId, SLOT_ACQUIRE)) {
            throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
        }

        // 6) 落库 PENDING 轮次（幂等唯一键兜底：并发下插入失败则回查）
        // V2 必须先拿租约再分配轮次 ID，排队过程中所有权移交给唯一执行任务。
        long leaseBegin = System.nanoTime();
        final String acceptedToken = acquireForAdmission(sessionId, tenantId);
        long leaseEnd = System.nanoTime();
        Turn turn = new Turn();
        turn.setTenantId(tenantId);
        turn.setSessionId(sessionId);
        turn.setUserId(userId);
        turn.setIdempotencyKey(request.getIdempotencyKey());
        turn.setUserMessage(request.getMessage());
        completion.prepare(turn, "SPLIT");
        turn.setStatus(ST_PENDING);
        turn.setTraceId(TraceContext.currentTraceId());
        turn.setCreatedAt(LocalDateTime.now());
        turn.setUpdatedAt(LocalDateTime.now());
        try {
            routeCoordinator.admit(turn, acceptedToken);
        } catch (Exception e) {
            releaseAdmission(sessionId, acceptedToken, tenantId);
            if (e instanceof BizException busy) {
                throw busy;
            }
            // 唯一键冲突 = 另一个实例刚插入同一幂等键，回查返回它的 turnId
            Optional<Turn> raced = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery()
                    .eq(Turn::getTenantId, tenantId)
                    .eq(Turn::getUserId, userId)
                    .eq(Turn::getIdempotencyKey, request.getIdempotencyKey()));
            if (raced.isPresent()) {
                return new TurnSubmitResponse(raced.get().getId(), raced.get().getSessionId(), raced.get().getStatus());
            }
            throw new BizException(ErrorCode.INTERNAL_ERROR, "轮次创建失败", e);
        }

        // 7) 提交异步执行（身份快照显式传入，不依赖 ThreadLocal）
        String traceId = TraceContext.currentTraceId();
        TenantContext.Identity snapshot = new TenantContext.Identity(tenantId, userId);
        Runnable dispatch = () -> dispatch(turn, acceptedNanos, leaseBegin, leaseEnd, snapshot,
                request, traceId, tenantId, sessionId, acceptedToken, admission);
        if (admission == null) {
            dispatch.run();
        } else {
            admission.defer(dispatch, () -> releaseAdmission(sessionId, acceptedToken, tenantId));
        }
        return new TurnSubmitResponse(turn.getId(), sessionId, ST_PENDING);
    }

    /** 仅在绑定已提交后启动执行池任务。拒绝时原轮次进入失败终态。 */
    private void dispatch(Turn turn, long acceptedNanos, long leaseBegin, long leaseEnd,
            TenantContext.Identity snapshot, TurnSubmitRequest request, String traceId, Long tenantId,
            Long sessionId, String acceptedToken, com.ai.service.EvaluationService.Admission admission) {
        try {
            if (admission != null) {
                admission.watch(() -> watchSlot(tenantId, sessionId, turn.getId(), snapshot));
            }
            var executor = admission == null ? turnExecutor : evaluationExecutor;
            executor.execute(completion.task(turn, acceptedNanos, leaseBegin, leaseEnd,
                    () -> executeTurn(turn.getId(), snapshot, request.getMessage(), traceId,
                    tenantId, sessionId, acceptedToken, request.getReplyToTurnId(), admission)));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            if (admission != null) {
                admission.stop();
            }
            try {
                failTurn(turn.getId(), tenantId, ErrorCode.CAPACITY_EXHAUSTED.getCode());
            } finally {
                releaseAdmission(sessionId, acceptedToken, tenantId);
            }
            throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
        }
    }

    /** 排队和执行期间均续评测配额。失权时中断本轮，过期槽位不可复活。 */
    private void watchSlot(long tenant, long session, long turn, TenantContext.Identity identity) {
        TenantContext.set(tenant, identity.getUserId());
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(15000);
                evaluation.authorize();
                if (!rateLimiter.slot(tenant, session, SLOT_RENEW)) {
                    throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
                }
            }
        } catch (InterruptedException done) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException lost) {
            log.warn("评测授权或配额失效 turnId={} type={}", turn, lost.getClass().getSimpleName());
            agentRuntime.interruptTurn(turn);
            failTurn(turn, tenant, ErrorCode.DEPENDENCY_UNAVAILABLE.getCode());
        } finally {
            TenantContext.clear();
        }
    }

    /** 落库前获取租约，失败释放配额。 */
    private String acquireForAdmission(long sessionId, long tenantId) {
        try {
            String token = sessionLease.tryAcquire(sessionId,
                    Duration.ofMillis(properties.getCapacity().getSessionLeaseTtlMs()));
            if (token == null) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
            return token;
        } catch (RuntimeException failure) {
            rateLimiter.slot(tenantId, sessionId, "release");
            throw failure;
        }
    }

    /**
     * 异步执行轮次：获取租约 → 改 RUNNING → 调真实模型流式 → 逐片推送 → 落终态 → 释放租约与配额。
     *
     * <p><b>finally 保证三条终态路径都收口</b>（tasks 2.9）：成功、失败、异常都落明确终态，
     * 并释放租约与租户配额，避免会话卡死。
     */
    @SuppressWarnings("PMD.MethodTooLongRule")
    private void executeTurn(long turnId, TenantContext.Identity identity, String message,
                             String traceId, Long tenantId, long sessionId, String leaseToken, Long replyTo,
                             com.ai.service.EvaluationService.Admission admission) {
        // R2 知识检索诊断收口用的会话 ID 快照：finally 里不再读 DB（那时轮次可能已被并发方收口），
        // 读到 null 说明本轮在取会话 ID 之前就异常了——那种情况下不可能发生过检索，finally 直接跳过 flush。
        Long knowledgeDiagSessionId = null;
        // 2026-12-12 修复 3：看门狗在轮次执行期持续续租，防止超过租约 TTL 后被另一实例接管
        SessionLease.Watchdog leaseWatchdog = null;
        TurnTrace.Scope versionScope = null;
        try {
            // 恢复 traceId 到执行线程 MDC，保证异步日志能串起同一条链路
            TraceContext.setTraceId(traceId);

            // 恢复身份到执行线程 ThreadLocal：MyBatis-Plus 租户拦截器会自动给
            // getById/updateById 等所有 SQL 注入 tenant_id 条件。异步线程没有请求上下文，
            // 若不注入，拦截器会加 tenant_id=null 导致 getById 查不到（真实踩坑）。
            // 用提交时快照的 identity 显式恢复，finally 中 clear 保证线程池线程复用不串号。
            TenantContext.set(identity.getTenantId(), identity.getUserId());

            // 工作线程复核受理时的租约，排队期间失租不得重新获取。
            if (admission != null) {
                evaluation.authorize();
                if (!rateLimiter.slot(tenantId, sessionId, SLOT_RENEW)) {
                    throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
                }
                TurnTrace.current().trace().setEvaluationMatcher(admission.getMatcher());
                TurnTrace.current().trace().setPermission(() -> {
                    evaluation.recheck(turnId);
                    sessionLease.requireOwner(sessionId, leaseToken);
                    if (!rateLimiter.slot(tenantId, sessionId, SLOT_RENEW)) {
                        throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
                    }
                });
                TurnTrace.current().trace().setEvaluationUsage(new com.ai.diagnostic.EvaluationUsage());
            }
            knowledgeDiagSessionId = sessionId;
            Duration ttl = Duration.ofMillis(properties.getCapacity().getSessionLeaseTtlMs());
            sessionLease.requireOwner(sessionId, leaseToken);
            // 2026-12-12 修复 3：启动看门狗续租。失权（租约被另一实例接管）时在看门狗线程
            // 恢复身份后调 failTurn 收口本轮——failTurn 的 CAS 幂等，不会覆盖已落的终态，
            // 从而阻止旧轮在会话被接管后继续提交旧状态（报告指出的核心风险）。
            long watchdogIntervalMs = Math.max(1L,
                    (long) (ttl.toMillis() * properties.getContext().getLeaseRenewRatio()));
            final long lostTurnId = turnId;
            final Long lostTenantId = tenantId;
            leaseWatchdog = sessionLease.startWatchdog(sessionId, leaseToken, ttl, watchdogIntervalMs, completion.bind(() -> {
                // 看门狗线程无请求上下文：显式恢复身份供 MyBatis 租户拦截器与日志使用，finally 清理防串号
                TenantContext.set(lostTenantId, identity.getUserId());
                try {
                    log.warn("会话租约失权，收口本轮防止旧状态提交：turnId={} sessionId={}",
                            lostTurnId, sessionId);
                    agentRuntime.interruptTurn(lostTurnId);
                    failTurn(lostTurnId, lostTenantId, ErrorCode.SESSION_BUSY.getCode());
                } finally {
                    TenantContext.clear();
                }
            }));

            // 2) 标记 RUNNING 并推状态事件。
            //    CAS 式迁移：WHERE status='PENDING' 原子保证——租约失败路径刚把它标 FAILED 的
            //    轮次不会被这里覆盖回 RUNNING（failTurn 与本迁移天然互斥）
            if (!turnRepository.transitionTo(turnId, ST_PENDING, ST_RUNNING)) {
                log.warn("PENDING→RUNNING CAS 失败（状态已被并发方迁移），终止执行：turnId={}", turnId);
                return;
            }
            eventPublisher.publish(turnId, tenantId, TurnEvent.TYPE_STATUS, ST_RUNNING);

            // 2.5) 输入守卫（tasks §5 + 守卫增强）：三级判定。守卫在执行线程内做——此时 turnId 已存在、
            //      TenantContext 已恢复（诊断落库需要租户身份），且不阻塞 HTTP 线程。
            //      多轮窗口（D-GM-4）：SUSPICIOUS 复核附带最近 N 轮摘要（组装在 service 层，
            //      guard 包收 DTO；查询失败组装器内部降级为空表）
            // 只在执行权 CAS 成功后绑定真实通道。诊断明细关闭时版本仍独立记录。
            versionScope = runtimeVersions.begin(turnId, agentRuntime.manifest(admission != null),
                    admission == null ? null : agentRuntime.manifest(false));
            var contextSpan = TurnTrace.current().child("CONTEXT", "装载复核上下文");
            List<String> reviewContext = guardContextAssembler.assemble(sessionId, turnId);
            contextSpan.attr("historyTurns", reviewContext.size()).finish("OK", "历史上下文已准备");
            var guardSpan = TurnTrace.current().child("GUARD", "输入安全检查");
            GuardDecision guard;
            try (var scope = guardSpan.enter()) {
                guard = inputGuardService.decide(message, reviewContext);
            }
            guardSpan.attr("hits", guard.getHits() == null ? 0 : guard.getHits().size())
                    .finish("OK", guard.getAction().name());
            diagnosticRecorder.recordGuardNode(turnId, tenantId, sessionId,
                    identity.getUserId(), message, guard);
            // 词条命中共表落库（守卫增强 D-GM-5）：跨实例聚合事实源；观测数据，失败不影响轮次
            guardWordLibraryService.recordHits(turnId, "INPUT", guard.getHits());
            if (guard.getAction() == GuardAction.BLOCK) {
                // 拦截终态（D-G-1 已拍板）：落 SUCCEEDED——轮次职责（安全处置）已完成；
                // 记 FAILED 会把攻击流量混进系统故障告警，且联动 fallbackText 兜底逻辑造成语义污染。
                // 全程不调主模型：诊断树里只有 guard 节点，无模型 span（spec 5.2 判据）。
                // CAS 收口：前置 RUNNING，守卫拦截一次写完
                if (!evaluation.finish(admission, turnId, () -> completion.finishWithResult(turnId, ST_RUNNING, ST_SUCCEEDED,
                        properties.getGuard().getBlockText(), null,
                        null, null, null, null, null, null, null, null),
                        properties.getGuard().getBlockText(), "BLOCK", "NOT_RUN", null)) {
                    return;
                }
                // 向用户推安全话术 + 带守卫标记的终态（前端/渠道可据 finishReason 区分拦截）
                completion.legacyAnswer(turnId, tenantId, properties.getGuard().getBlockText());
                completion.terminal(turnId, tenantId,
                        "{\"status\":\"SUCCEEDED\",\"finishReason\":\"GUARD_BLOCKED\"}");
                log.info("守卫拦截终态：turnId={} action={} tenantId={}", turnId, guard.getAction(), tenantId);
                return;
            }
            // 2.6) 模型输入选择：SANITIZE 用净化文本（turn.user_message 已存原文，D-G-2 不受影响）
            String modelInput = guard.getAction() == GuardAction.SANITIZE
                    ? guard.getSanitizedText() : message;

            // 仅使用通过守卫的输入，首轮决策与工具执行共享同一个受控上下文。
            var routing = TurnTrace.current().child("ROUTE", "加载意图与接续状态");
            RouteRun route = routeCoordinator.open(tenantId, identity.getUserId(), sessionId, turnId,
                    replyTo, modelInput, leaseToken);
            routing.finish("OK", "意图识别 V2");
            recordApprovedInput(turnId, sessionId, leaseToken, modelInput);
            if (admission != null) {
                evaluation.authorize();
            }
            ModelCallResult result = agentRuntime.routed(tenantId, identity.getUserId(), sessionId, turnId,
                    leaseToken, List.of(ModelMessage.user(modelInput)), route);

            // 4) 终态三分支（tasks 2.9 + 2.10）：CANCELLED=用户取消落 INTERRUPTED；
            //    FALLBACK=模型全耗尽落失败；否则成功。
            sessionLease.requireOwner(sessionId, leaseToken);
            boolean stopping = SHUTDOWN.equals(result.getFinishReason());
            boolean cancelled = stopping || "CANCELLED".equals(result.getFinishReason());
            boolean success = !cancelled && !"FALLBACK".equals(result.getFinishReason())
                    && !"INPUT_TOKEN_BUDGET_EXCEEDED".equals(result.getFinishReason());
            if (cancelled) {
                // 中断不建立焦点。已完成的主 Agent 和领域子 Agent 调用仍有成本，只计入已上报的用量。
                TokenUsageService.UsageSnapshot spent = tokenUsageService.snapshot(turnId);
                diagnosticRecorder.recordUsage(turnId, spent.inputTokens(), spent.outputTokens(),
                        spent.totalTokens(), spent.callDetails());
                if (!completion.finishWithResult(turnId, ST_RUNNING, ST_INTERRUPTED,
                        result.getText() == null ? "" : result.getText(), stopping ? SHUTDOWN : "用户取消",
                        null, null, null, spent.inputTokens(), spent.outputTokens(), spent.totalTokens(),
                        spent.modelCalls(), null)) {
                    return;
                }
                completion.terminal(turnId, tenantId,
                        stopping ? "{\"status\":\"INTERRUPTED\",\"finishReason\":\"SHUTDOWN\"}"
                                : "{\"status\":\"INTERRUPTED\",\"finishReason\":\"CANCELLED\"}");
                // 清理 turn 级取消标志：Runtime 已注销执行句柄，这里统一删标志
                turnCancelService.clearCancel(turnId);
                log.info("轮次取消终态：turnId={} tenantId={}", turnId, tenantId);
                return;
            }
            // 整段复检后才会提交和发送答复。
            String rawAnswer = result.getText();
            var outputSpan = TurnTrace.current().child("OUTPUT", "输出安全复检");
            GuardDecision outputDecision;
            try (var scope = outputSpan.enter()) {
                outputDecision = inputGuardService.decideOutput(rawAnswer);
            }
            outputSpan.finish("OK", outputDecision.getAction().name());
            String finalAnswer;
            if (outputDecision.getAction() == GuardAction.BLOCK) {
                // 输出违规时只发送安全话术。
                finalAnswer = properties.getGuard().getBlockText();
            } else {
                finalAnswer = PiiPatterns.mask(rawAnswer);
            }
            diagnosticRecorder.recordOutputNode(turnId, tenantId, sessionId,
                    identity.getUserId(), outputDecision, rawAnswer);
            // 输出侧词条命中共表（hitSide=OUTPUT，与输入侧区分统计）
            guardWordLibraryService.recordHits(turnId, "OUTPUT", outputDecision.getHits());
            // token 计量（tasks 3.4）：从 Redis 轮账本读快照，一次写入 turn 四列（前端展示 +
            // 平台对账事实源）；同收口点把每次调用明细写进 detail_json.usage.calls[]。
            // 两者数值同源，账本读失败返回全 0（不因观测数据让终态落库失败）。
            TokenUsageService.UsageSnapshot usage = tokenUsageService.snapshot(turnId);
            diagnosticRecorder.recordUsage(turnId, usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.callDetails());
            log.info("轮次 token 汇总：turnId={} input={} output={} total={} calls={}",
                    turnId, usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.modelCalls());
            // 终态 CAS 收口：前置 RUNNING，答复/失败原因/token 四列/recalledIds 一次写完。
            // 落库口径 = 复检 → 打码 → 落库（design §7）；CAS 未命中说明被并发方先收口，
            // 保持其终态不覆盖（状态机单向），日志留痕
            // 快照只在输出放行、查询成功且本轮仍持有租约时，与终态一同提交。
            String routeJson = success && outputDecision.getAction() != GuardAction.BLOCK
                    ? route.snapshot(finalAnswer, System.currentTimeMillis()) : null;
            diagnosticRecorder.recordNode(turnId, tenantId, sessionId, identity.getUserId(), root ->
                    route.diagnostics(root, routeJson != null));
            java.util.function.BooleanSupplier commit = () -> completion.finishWithResult(turnId, ST_RUNNING,
                    success ? ST_SUCCEEDED : ST_FAILED, finalAnswer, success ? null : result.getFinishReason(),
                    route.tags(), route.routedAgent(), null,
                    usage.inputTokens(), usage.outputTokens(), usage.totalTokens(), usage.modelCalls(),
                    recalledIdsCodec.encode(result.getRecalledMemoryIds()), routeJson);
            boolean finished = routeCoordinator.finish(tenantId, identity.getUserId(), sessionId,
                    turnId, leaseToken, () -> evaluation.finish(admission, turnId, commit, finalAnswer,
                            guard.getAction().name(), outputDecision.getAction().name(), route));
            if (!finished) {
                log.warn("分离式终态 CAS 未命中（状态已被并发方迁移）：turnId={}", turnId);
                return;
            }

            completion.legacyAnswer(turnId, tenantId, finalAnswer);
            String terminalStatus = success ? ST_SUCCEEDED : ST_FAILED;

            String terminalPayload = String.format("{\"status\":\"%s\",\"finishReason\":\"%s\"}",
                    terminalStatus, result.getFinishReason() == null ? "" : result.getFinishReason());
            completion.terminal(turnId, tenantId, terminalPayload);
            log.info("轮次终态：turnId={} status={} tenantId={}", turnId, terminalStatus, tenantId);
        } catch (Exception e) {
            log.error("轮次执行异常：turnId={} err={}", turnId, e.getClass().getSimpleName(), e);
            failTurn(turnId, tenantId, e instanceof BizException biz ? biz.getErrorCode().getCode() : ErrorCode.INTERNAL_ERROR.getCode());
        } finally {
            try {
                // 清理身份前封存版本，独立事务失败不改变已提交的问答。
                if (versionScope != null) {
                    versionScope.close();
                }
                // sessionId 为 null 表示本轮在取会话 ID 前就异常了，不可能发生过检索，直接跳过。
                // 必须在 TenantContext.clear() 之前：诊断落库依赖 MyBatis 租户拦截器读到的身份。
                try {
                    if (TurnTrace.current().trace() == null && knowledgeDiagSessionId != null) {
                        knowledgeDiagnostics.flushTurn(turnId, tenantId, knowledgeDiagSessionId,
                                identity.getUserId());
                    }
                } finally {
                    // unregister 兜底：flushTurn 已原子取走条目，这里再清一次只为覆盖
                    // 「走到 flush 之前就异常」的极端路径，防止条目残留
                    knowledgeDiagnostics.unregister(turnId);
                }
            } finally {
                try {
                    if (leaseWatchdog != null) {
                        leaseWatchdog.stop();
                    }
                } finally {
                    // 诊断、租约或配额存储异常也必须清理工作线程的身份。
                    try {
                        if (admission != null) {
                            admission.stop();
                        }
                        releaseAdmission(sessionId, leaseToken, tenantId);
                    } finally {
                        TraceContext.clear();
                        TenantContext.clear();
                    }
                }
            }
        }
    }

    /** 释放本次受理占用的资源。租约释放失败时仍需尝试归还租户配额。 */
    private void releaseAdmission(long sessionId, String token, long tenantId) {
        try {
            sessionLease.release(sessionId, token);
        } finally {
            rateLimiter.slot(tenantId, sessionId, "release");
        }
    }

    /** 统一失败收口：落 FAILED 终态 + 推兜底话术与终态事件。 */
    private void failTurn(long turnId, Long tenantId, String reason) {
        try {
            // CAS 兜底收口：先试 PENDING（执行线程在租约获取前失败的场景——轮次还是
            // PENDING），未命中再试 RUNNING（执行中途异常）——总有一次命中真实状态；
            // 都未命中说明已被并发方收口（如取消先到），保持其终态不覆盖
            boolean first = completion.finishWithResult(turnId, ST_PENDING, ST_FAILED,
                    properties.getModel().getFallbackText(), reason, null, null, null, null, null, null, null, null);
            if (!first && !completion.finishWithResult(turnId, ST_RUNNING, ST_FAILED,
                    properties.getModel().getFallbackText(), reason,
                    null, null, null, null, null, null, null, null)) {
                return;
            }
            completion.legacyAnswer(turnId, tenantId, properties.getModel().getFallbackText());
            completion.terminal(turnId, tenantId,
                    String.format("{\"status\":\"FAILED\",\"reason\":\"%s\"}", reason));
        } catch (Exception e) {
            log.error("失败收口自身出错：turnId={}", turnId, e);
        }
    }

    /** 只把通过守卫且即将发送给 Agent 的文本纳入后续恢复。 */
    private void recordApprovedInput(long turnId, long sessionId, String token, String input) {
        sessionLease.requireOwner(sessionId, token);
        if (!turnRepository.recordModelUserMessage(turnId, input)) {
            throw new BizException(ErrorCode.SESSION_BUSY);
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
