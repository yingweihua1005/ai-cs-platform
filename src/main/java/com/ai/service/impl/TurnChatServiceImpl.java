package com.ai.service.impl;

import com.ai.diagnostic.TurnTrace;
import com.ai.agent.HarnessAgentRuntime;
import com.ai.agent.intent.v2.RouteCoordinator;
import com.ai.agent.intent.v2.RouteRun;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.PiiPatterns;
import com.ai.common.TenantContext;
import com.ai.common.TraceContext;
import com.ai.config.AiCsProperties;
import com.ai.dto.ModelCallResult;
import com.ai.dto.ModelMessage;
import com.ai.dto.TurnSubmitRequest;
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
import com.ai.service.SseHeartbeat;
import com.ai.service.TokenUsageService;
import com.ai.service.TurnChatService;
import com.ai.service.TurnRateLimiter;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 合并式对话实现：执行与连接生命周期绑定，delta 直接写 SSE 响应体（Coze / Dify stream 风格）。
 *
 * <p><b>与分离式的本质差异</b>（2026-12-06 用户拍板，两条链路刻意独立）：
 * <ul>
 *   <li><b>无事件基础设施</b>：不写 turn_event、不发 Redis Pub/Sub、无订阅、无 DB 补漏。
 *       执行结果直接写进响应连接，"订阅落后于发布"的竞态因不存在订阅动作而结构性消除；</li>
 *   <li><b>连接即生命周期</b>：客户端断开时流丢失，但执行继续、答案照常落 turn 表
 *       （用户刷新后可经 GET /api/turns/{id} 取回完整结果——与 Coze/Dify 的历史兜底同构）；</li>
 *   <li><b>租约同步获取</b>：会话忙在流开始前以 JSON 409 返回（流前错误走 HTTP 状态码），
 *       不占用 SSE 通道表达错误。</li>
 * </ul>
 *
 * <p><b>共享底座</b>：HarnessAgentRuntime（同一智能体、同一份会话记忆——分离式与合并式
 * 交替提问可互相接续）、turn 表、限流、租约、幂等键、租户隔离。
 *
 * <p><b>seq 说明</b>：本链路事件不落库、不跨节点消费，SSE 里的 seq 仅为**连接内**的
 * 顺序号（类比 SSE 协议的 id: 字段），用进程内计数器是正确语义，不冒充全局序号；
 * 跨节点一致的全局事件序号属于分离式链路的职责（Redis INCR）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnChatServiceImpl implements TurnChatService {
    private static final String RESERVED_PREFIX = "aqp1-";

    private static final String REPLAY = "replay";

    private final com.ai.service.TurnCompletion completion;
    private final TurnRepository turnRepository;
    private final RouteCoordinator routeCoordinator;
    private final SessionRepository sessionRepository;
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
    /** SSE 心跳（tasks 2.6）：连接级保活帧，模型生成静默期防代理掐断。 */
    private final SseHeartbeat sseHeartbeat;
    /** 知识检索诊断收集器（R2 D-R2-6）：工具线程入队、链路层轮次收口统一写 DB。 */
    private final com.ai.knowledge.KnowledgeDiagnostics knowledgeDiagnostics;

    /** 与分离式共用同一个有界执行池：任务时长画像一致（模型生成期），容量语义统一。 */
    @Qualifier("turnExecutor")
    private final ThreadPoolTaskExecutor turnExecutor;

    /** SSE 超时：合并式连接覆盖整次模型生成，与分离式订阅同一上限。 */
    private static final long SSE_TIMEOUT_MS = 600_000L;

    private static final String ST_PENDING = "PENDING";
    private static final String ST_RUNNING = "RUNNING";
    private static final String ST_SUCCEEDED = "SUCCEEDED";
    private static final String ST_FAILED = "FAILED";
    private static final String SHUTDOWN = "SHUTDOWN";
    private static final String ST_INTERRUPTED = "INTERRUPTED";

    /**
     * 分离式对话入口：校验身份 → 用户限流 → 幂等判断 → 提交轮次并返回 SseEmitter。
     * 与 TurnStreamServiceImpl 共享轮次状态与 Redis 事件通道，保证两种链路语义一致。
     */
    @Override
    @SuppressWarnings("PMD.MethodTooLongRule")
    public SseEmitter chat(TurnSubmitRequest request) {
        if (properties.getEvaluation().reserved(TenantContext.currentTenantId())
                || request.getIdempotencyKey().startsWith(RESERVED_PREFIX)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        long acceptedNanos = System.nanoTime();
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        Long tenantId = identity.getTenantId();
        String userId = identity.getUserId();

        // 1) 用户频率限流（与分离式同一 Redis 计数）
        if (!rateLimiter.allowUser(tenantId, userId)) {
            throw new BizException(ErrorCode.RATE_LIMITED);
        }

        // 1.5) 用户日 token 额度（tasks 3.4）：与分离式同一检查，防合并式入口绕过。
        //      超额/Redis 故障抛业务异常，由全局异常处理器转成明确话术。
        tokenUsageService.enforceQuota(tenantId, userId);

        // 2) 幂等：已终态 → 重放最终答案（不调模型）；未终态 → 会话忙
        Optional<Turn> existing = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery()
                .eq(Turn::getTenantId, tenantId)
                .eq(Turn::getUserId, userId)
                .eq(Turn::getIdempotencyKey, request.getIdempotencyKey()));
        if (existing.isPresent()) {
            Turn t = existing.get();
            if (!ST_PENDING.equals(t.getStatus()) && !ST_RUNNING.equals(t.getStatus())) {
                log.info("合并式幂等重放：turnId={} status={}", t.getId(), t.getStatus());
                SseEmitter replay = new SseEmitter(SSE_TIMEOUT_MS);
                long tid = t.getId();
                String answer = t.getAnswer() == null ? "" : t.getAnswer();
                String status = t.getStatus();
                AtomicBoolean replayGone = new AtomicBoolean(false);
                AtomicLong replaySeq = new AtomicLong();
                turnExecutor.execute(() -> {
                    // 已中断时可能只有未经输出复检的审计片段，重放仅返回原终态。
                    if (!ST_INTERRUPTED.equals(status)) {
                        sendDelta(replay, tid, replaySeq, answer, replayGone);
                    }
                    sendTerminal(replay, tid, status, REPLAY, replayGone);
                    replay.complete();
                });
                return replay;
            }
            throw new BizException(ErrorCode.SESSION_BUSY);
        }

        // 3) 会话归属校验 / 新建（与分离式同一三元组校验）
        Long sessionId = resolveSession(request.getSessionId(), tenantId, userId);

        // 4) 租户并发配额 + 会话租约：同步获取，忙则流开始前 409（不进 SSE 通道）
        if (!rateLimiter.acquireTenantSlot(tenantId)) {
            throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
        }
        Duration ttl = Duration.ofMillis(properties.getCapacity().getSessionLeaseTtlMs());
        long leaseBegin = System.nanoTime();
        String leaseToken;
        try {
            leaseToken = sessionLease.tryAcquire(sessionId, ttl);
            if (leaseToken == null) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
        } catch (RuntimeException failure) {
            rateLimiter.releaseTenantSlot(tenantId);
            throw failure;
        }

        // 5) 落库 PENDING（幂等唯一键兜底：并发冲突回查处理）
        long leaseEnd = System.nanoTime();
        Turn turn = new Turn();
        turn.setTenantId(tenantId);
        turn.setSessionId(sessionId);
        turn.setUserId(userId);
        turn.setIdempotencyKey(request.getIdempotencyKey());
        turn.setUserMessage(request.getMessage());
        completion.prepare(turn, "BOUND");
        turn.setStatus(ST_PENDING);
        turn.setTraceId(TraceContext.currentTraceId());
        turn.setCreatedAt(LocalDateTime.now());
        turn.setUpdatedAt(LocalDateTime.now());
        try {
            routeCoordinator.admit(turn, leaseToken);
        } catch (Exception e) {
            // 另一实例刚插入同一幂等键：释放本实例占用的租约/配额，按幂等口径回查
            releaseAdmission(sessionId, leaseToken, tenantId);
            if (e instanceof BizException busy) {
                throw busy;
            }
            Optional<Turn> raced = turnRepository.getOneOpt(Wrappers.<Turn>lambdaQuery()
                    .eq(Turn::getTenantId, tenantId)
                    .eq(Turn::getUserId, userId)
                    .eq(Turn::getIdempotencyKey, request.getIdempotencyKey()));
            if (raced.isPresent()) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
            throw new BizException(ErrorCode.INTERNAL_ERROR, "轮次创建失败", e);
        }

        // 6) 返回 SSE 流，执行任务绑连接（断开不中断执行，答案照常落库）
        // 10 分钟超时。SseEmitter 是 Spring 的 SSE 句柄。方法 return emitter 时，HTTP 响应并没有
        // 结束——Spring MVC 看到返回值是 SseEmitter，会把这个连接挂起（异步 Servlet），谁持有这个
        // emitter 对象，谁就能往这条连接上写数据
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        long turnId = turn.getId();
        String traceId = TraceContext.currentTraceId();
        TenantContext.Identity snapshot = new TenantContext.Identity(tenantId, userId);
        AtomicBoolean clientGone = new AtomicBoolean(false);
        // 心跳（tasks 2.6）：连接建成即挂保活帧。本链路所有收口路径（正常/拦截/寒暄/
        // 澄清/取消/异常）最终都调 emitter.complete() 或对端断开，二者必然触发
        // 下方 onCompletion/onError/onTimeout 之一——三回调统一取消心跳即全覆盖，
        // 无需在每个 complete() 点重复埋点。
        java.util.concurrent.ScheduledFuture<?> heartbeatFuture = sseHeartbeat.start(emitter, turnId);
        emitter.onCompletion(() -> {
            clientGone.set(true);
            sseHeartbeat.cancel(heartbeatFuture);
        });
        emitter.onError(e -> {
            clientGone.set(true);
            sseHeartbeat.cancel(heartbeatFuture);
        });//  // 推送出错（典型：对端断开）
        emitter.onTimeout(() -> {
            clientGone.set(true);
            sseHeartbeat.cancel(heartbeatFuture);
            emitter.complete();
        });
        try {
            //把执行交给有界线程池。Tomcat 工作线程池很有限（默认 200）。模型生成要几十秒，若在 HTTP 线程上同步跑，200 个并发对话就把 Tomcat 占满，整个应用连登录、查列表都卡死。交给独立的有界池，HTTP 线程 return emitter 后立刻归还 Tomcat
            //executeBound会调用harnessagent
            turnExecutor.execute(completion.task(turn, acceptedNanos, leaseBegin, leaseEnd,
                    () -> executeBound(turnId, sessionId, snapshot,
                    request.getMessage(), traceId, tenantId, leaseToken, emitter, clientGone, request.getReplyToTurnId())));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            try {
                sseHeartbeat.cancel(heartbeatFuture);
                failTurnQuietly(turnId, ErrorCode.INTERNAL_ERROR.getCode());
            } finally {
                releaseAdmission(sessionId, leaseToken, tenantId);
            }
            throw new BizException(ErrorCode.CAPACITY_EXHAUSTED);
        }
        return emitter;
    }

    /**
     * 绑连接执行：改 RUNNING → 调模型（delta 直写响应体）→ 落终态 → terminal → 关流。
     * finally 收口租约/配额/上下文，保证任何路径不卡会话。
     */
    @SuppressWarnings("PMD.MethodTooLongRule")
    private void executeBound(long turnId, long sessionId, TenantContext.Identity identity,
                              String message, String traceId, Long tenantId,
                              String leaseToken, SseEmitter emitter, AtomicBoolean clientGone, Long replyTo) {
        // 2026-12-12 修复 3：看门狗在合并式执行期持续续租，失权时 CAS 收口本轮
        SessionLease.Watchdog leaseWatchdog = null;
        TurnTrace.Scope versionScope = null;
        try {
            TraceContext.setTraceId(traceId);
            TenantContext.set(identity.getTenantId(), identity.getUserId());

            java.time.Duration ttl = java.time.Duration.ofMillis(
                    properties.getCapacity().getSessionLeaseTtlMs());
            long watchdogIntervalMs = Math.max(1L,
                    (long) (ttl.toMillis() * properties.getContext().getLeaseRenewRatio()));
            final long lostTurnId = turnId;
            leaseWatchdog = sessionLease.startWatchdog(sessionId, leaseToken, ttl,
                    watchdogIntervalMs, completion.bind(() -> {
                        // 看门狗线程无请求上下文：恢复身份供租户拦截器使用，CAS 收口后清理
                        TenantContext.set(identity.getTenantId(), identity.getUserId());
                        try {
                            log.warn("合并式会话租约失权，收口本轮：turnId={} sessionId={}",
                                    lostTurnId, sessionId);
                            agentRuntime.interruptTurn(lostTurnId);
                            if (failTurnQuietly(lostTurnId, ErrorCode.SESSION_BUSY.getCode())) {
                                sendTerminal(emitter, lostTurnId, ST_FAILED, ErrorCode.SESSION_BUSY.getCode(), clientGone);
                                emitter.complete();
                            }
                        } finally {
                            TenantContext.clear();
                        }
                    }));

            // RUNNING（无事件发布——本链路无事件设施）。
            // CAS 式迁移：WHERE status='PENDING' 由 DB 原子保证只有本执行流能推进状态机；
            // 迁移失败说明轮次已被并发方（失败收口/未来收割）标终态，此时不能再继续执行
            if (!turnRepository.transitionTo(turnId, ST_PENDING, ST_RUNNING)) {
                log.warn("PENDING→RUNNING CAS 失败（状态已被并发方迁移），终止执行：turnId={}", turnId);
                return;
            }

            // 2.5) 输入守卫（tasks §5 + 守卫增强）：与分离式同一语义（D-G-1：拦截落 SUCCEEDED + 安全话术）。
            //      执行线程内做——TenantContext 已恢复，诊断落库的租户身份可用。
            //      多轮窗口（D-GM-4）与词条命中落库（D-GM-5）同分离式口径。
            // 只在执行权 CAS 成功后绑定真实通道。诊断明细关闭时版本仍独立记录。
            versionScope = runtimeVersions.begin(turnId, agentRuntime.manifest(false), null);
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
            guardWordLibraryService.recordHits(turnId, "INPUT", guard.getHits());
            if (guard.getAction() == GuardAction.BLOCK) {
                // 拦截终态：不调主模型；SSE 推安全话术 + GUARD_BLOCKED 终态后关流。
                // CAS 收口：前置 RUNNING——若已被并发方标终态则不再覆盖（状态机单向性）
                if (!completion.finishWithResult(turnId, ST_RUNNING, ST_SUCCEEDED,
                        properties.getGuard().getBlockText(), null,
                        null, null, null, null, null, null, null, null)) {
                    return;
                }
                sendDelta(emitter, turnId, new AtomicLong(), properties.getGuard().getBlockText(), clientGone);
                sendTerminal(emitter, turnId, ST_SUCCEEDED, "GUARD_BLOCKED", clientGone);
                emitter.complete();
                log.info("守卫拦截终态（合并式）：turnId={} tenantId={}", turnId, tenantId);
                return;
            }

            AtomicLong seq = new AtomicLong();
            // SANITIZE 时传净化文本（D-G-2：turn.user_message 已存原文）
            String modelInput = guard.getAction() == GuardAction.SANITIZE
                    ? guard.getSanitizedText() : message;

            // 仅使用通过守卫的输入，首轮决策与工具执行共享同一个受控上下文。
            var routing = TurnTrace.current().child("ROUTE", "加载意图与接续状态");
            RouteRun route = routeCoordinator.open(tenantId, identity.getUserId(), sessionId, turnId,
                    replyTo, modelInput, leaseToken);
            routing.finish("OK", "意图识别 V2");
            recordApprovedInput(turnId, sessionId, leaseToken, modelInput);
            ModelCallResult result = agentRuntime.routed(tenantId, identity.getUserId(), sessionId, turnId,
                    leaseToken, List.of(ModelMessage.user(modelInput)), route);
            // tasks 2.10：CANCELLED → 落 INTERRUPTED 终态 + terminal(CANCELLED) + 关流。
            sessionLease.requireOwner(sessionId, leaseToken);
            boolean stopping = SHUTDOWN.equals(result.getFinishReason());
            boolean cancelled = stopping || "CANCELLED".equals(result.getFinishReason());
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
                sendTerminal(emitter, turnId, ST_INTERRUPTED, result.getFinishReason(), clientGone);
                emitter.complete();
                turnCancelService.clearCancel(turnId);
                log.info("合并式轮次取消终态：turnId={} tenantId={}", turnId, tenantId);
                return;
            }
            boolean success = !"FALLBACK".equals(result.getFinishReason())
                    && !"INPUT_TOKEN_BUDGET_EXCEEDED".equals(result.getFinishReason());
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
                finalAnswer = properties.getGuard().getBlockText();
            } else {
                finalAnswer = PiiPatterns.mask(rawAnswer);
            }
            diagnosticRecorder.recordOutputNode(turnId, tenantId, sessionId,
                    identity.getUserId(), outputDecision, rawAnswer);
            guardWordLibraryService.recordHits(turnId, "OUTPUT", outputDecision.getHits());
            // token 计量（tasks 3.4）：读轮账本快照写 turn 四列 + 诊断 usage 明细（同源双写）
            TokenUsageService.UsageSnapshot usage = tokenUsageService.snapshot(turnId);
            diagnosticRecorder.recordUsage(turnId, usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.callDetails());
            // 终态 CAS 收口：前置 RUNNING，一次写完答复/失败原因/token 四列/recalledIds。
            // 落库口径 = 复检 → 打码 → 落库（design §7）；CAS 失败（被并发方标终态）时
            // 不覆盖既有终态——状态机单向，日志留痕
            // 快照只在输出放行、查询成功且本轮仍持有租约时，与终态一同提交。
            String routeJson = success && !clientGone.get() && outputDecision.getAction() != GuardAction.BLOCK
                    ? route.snapshot(finalAnswer, System.currentTimeMillis()) : null;
            diagnosticRecorder.recordNode(turnId, tenantId, sessionId, identity.getUserId(), root ->
                    route.diagnostics(root, routeJson != null));
            java.util.function.BooleanSupplier commit = () -> completion.finishWithResult(turnId, ST_RUNNING,
                    success ? ST_SUCCEEDED : ST_FAILED, finalAnswer, success ? null : result.getFinishReason(),
                    route.tags(), route.routedAgent(), null,
                    usage.inputTokens(), usage.outputTokens(), usage.totalTokens(), usage.modelCalls(),
                    recalledIdsCodec.encode(result.getRecalledMemoryIds()), routeJson);
            boolean finished = routeCoordinator.finish(tenantId, identity.getUserId(), sessionId,
                    turnId, leaseToken, commit);
            if (!finished) {
                log.warn("合并式终态 CAS 未命中（状态已被并发方迁移）：turnId={}", turnId);
                return;
            }

            // 写 terminal 事件，合并式链路的收尾函数：往 SSE 连接上推最后一条 terminal 事件。表示这轮回复结束

            sendDelta(emitter, turnId, seq, finalAnswer, clientGone);
            sendTerminal(emitter, turnId,
                    success ? ST_SUCCEEDED : ST_FAILED,
                    result.getFinishReason() == null ? "" : result.getFinishReason(), clientGone);
            // 紧随其后：正常关闭 SSE 连接 → 触发 onCompletion → clientGone=true。terminal → complete 是固定顺序：先告诉前端“结束了”，再关服务端连接。
            emitter.complete();//
            log.info("合并式轮次终态：turnId={} status={} tenantId={}", turnId,
                    success ? ST_SUCCEEDED : ST_FAILED, tenantId);
        } catch (Exception e) {
            log.error("合并式轮次执行异常：turnId={} err={}", turnId, e.getClass().getSimpleName(), e);
            String reason = e instanceof BizException biz ? biz.getErrorCode().getCode() : ErrorCode.INTERNAL_ERROR.getCode();
            if (failTurnQuietly(turnId, reason)) {
                sendDelta(emitter, turnId, new AtomicLong(), properties.getModel().getFallbackText(), clientGone);
                sendTerminal(emitter, turnId, ST_FAILED, reason, clientGone);
                emitter.complete();
            }
        } finally {
            try {
                // 清理身份前封存版本，独立事务失败不改变已提交的问答。
                if (versionScope != null) {
                    versionScope.close();
                }
                // unregister 兜底：flushTurn 已原子取走条目，这里再清一次只为覆盖
                // 「走到 flush 之前就异常」的极端路径，防止条目残留。
                // 必须在 TenantContext.clear() 之前：诊断落库依赖 MyBatis 租户拦截器读到的身份。
                try {
                    if (TurnTrace.current().trace() == null) {
                        knowledgeDiagnostics.flushTurn(turnId, tenantId, sessionId, identity.getUserId());
                    }
                } finally {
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
            rateLimiter.releaseTenantSlot(tenantId);
        }
    }

    /** 写一条 delta：客户端已断开则跳过（执行与落库继续）。 */
    private void sendDelta(SseEmitter emitter, long turnId, AtomicLong seq,
                           String payload, AtomicBoolean clientGone) {
        if (clientGone.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name("delta")
                    .data(new com.ai.dto.TurnEvent(turnId, seq.incrementAndGet(), TurnEvent.TYPE_DELTA, payload)));
            completion.wrote(turnId, payload);
        } catch (Exception e) {
            clientGone.set(true);
        }
    }

    /** 写 terminal 事件。 */
    private void sendTerminal(SseEmitter emitter, long turnId, String status,
                              String finishReason, AtomicBoolean clientGone) {
        if (clientGone.get()) {
            if (!REPLAY.equals(finishReason)) {
                completion.sent(turnId, true);
            }
            return;
        }
        try {
            String payload = String.format("{\"status\":\"%s\",\"finishReason\":\"%s\"}", status, finishReason);
            emitter.send(SseEmitter.event().name("terminal")
                    .data(new com.ai.dto.TurnEvent(turnId, 0L, TurnEvent.TYPE_TERMINAL, payload)));
        } catch (Exception e) {
            clientGone.set(true);
        } finally {
            if (!REPLAY.equals(finishReason)) {
                completion.sent(turnId, clientGone.get());
            }
        }
    }

    /** 执行池拒绝等场景的静默失败收口：只落库终态，不动 SSE（流尚未开始）。 */
    private boolean failTurnQuietly(long turnId, String reason) {
        try {
            // CAS 兜底收口：PENDING/RUNNING 皆可标 FAILED（调用场景是任务没跑或半途异常）。
            // 两次尝试的 expect 不同：先把 PENDING 标掉，再把 RUNNING 标掉——
            // 总有一次命中真实状态；都未命中说明已被并发方收口，保持其终态不覆盖
            return completion.finishWithResult(turnId, ST_PENDING, ST_FAILED,
                    properties.getModel().getFallbackText(), reason, null, null, null, null, null, null, null, null)
                    || completion.finishWithResult(turnId, ST_RUNNING, ST_FAILED,
                        properties.getModel().getFallbackText(), reason,
                        null, null, null, null, null, null, null, null);
        } catch (Exception e) {
            log.error("合并式失败收口自身出错：turnId={}", turnId, e);
            return false;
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
        if (s == null || !tenantId.equals(s.getTenantId()) || !userId.equals(s.getUserId())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return sessionId;
    }
}
