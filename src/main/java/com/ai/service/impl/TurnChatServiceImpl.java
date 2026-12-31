package com.ai.service.impl;

import com.ai.agent.HarnessAgentRuntime;
import com.ai.agent.intent.IntentCategory;
import com.ai.agent.intent.IntentOrchestrationService;
import com.ai.agent.intent.IntentResult;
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
import java.util.ArrayList;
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

    private final TurnRepository turnRepository;
    private final SessionRepository sessionRepository;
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
    private static final String ST_INTERRUPTED = "INTERRUPTED";

    /**
     * 分离式对话入口：校验身份 → 用户限流 → 幂等判断 → 提交轮次并返回 SseEmitter。
     * 与 TurnStreamServiceImpl 共享轮次状态与 Redis 事件通道，保证两种链路语义一致。
     */
    @Override
    @SuppressWarnings("PMD.MethodTooLongRule")
    public SseEmitter chat(TurnSubmitRequest request) {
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
                    sendDelta(replay, tid, replaySeq, answer, replayGone);
                    sendTerminal(replay, tid, status, "replay", replayGone);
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
        String leaseToken = sessionLease.tryAcquire(sessionId, ttl);
        if (leaseToken == null) {
            rateLimiter.releaseTenantSlot(tenantId);
            throw new BizException(ErrorCode.SESSION_BUSY);
        }

        // 5) 落库 PENDING（幂等唯一键兜底：并发冲突回查处理）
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
            // 另一实例刚插入同一幂等键：释放本实例占用的租约/配额，按幂等口径回查
            sessionLease.release(sessionId, leaseToken);
            rateLimiter.releaseTenantSlot(tenantId);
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
        // 槽位门/取消/混合/异常）最终都调 emitter.complete() 或对端断开，二者必然触发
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
            turnExecutor.execute(() -> executeBound(turnId, sessionId, snapshot,
                    request.getMessage(), traceId, tenantId, leaseToken, emitter, clientGone));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            sessionLease.release(sessionId, leaseToken);
            rateLimiter.releaseTenantSlot(tenantId);
            failTurnQuietly(turnId, ErrorCode.INTERNAL_ERROR.getCode());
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
                              String leaseToken, SseEmitter emitter, AtomicBoolean clientGone) {
        // 2026-12-12 修复 3：看门狗在合并式执行期持续续租，失权时 CAS 收口本轮
        SessionLease.Watchdog leaseWatchdog = null;
        try {
            TraceContext.setTraceId(traceId);
            TenantContext.set(identity.getTenantId(), identity.getUserId());

            java.time.Duration ttl = java.time.Duration.ofMillis(
                    properties.getCapacity().getSessionLeaseTtlMs());
            long watchdogIntervalMs = Math.max(1L,
                    (long) (ttl.toMillis() * properties.getContext().getLeaseRenewRatio()));
            final long lostTurnId = turnId;
            leaseWatchdog = sessionLease.startWatchdog(sessionId, leaseToken, ttl,
                    watchdogIntervalMs, () -> {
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
                    });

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
            List<String> reviewContext = guardContextAssembler.assemble(sessionId, turnId);
            GuardDecision guard = inputGuardService.decide(message, reviewContext);
            diagnosticRecorder.recordGuardNode(turnId, tenantId, sessionId,
                    identity.getUserId(), message, guard);
            guardWordLibraryService.recordHits(turnId, "INPUT", guard.getHits());
            if (guard.getAction() == GuardAction.BLOCK) {
                // 拦截终态：不调主模型；SSE 推安全话术 + GUARD_BLOCKED 终态后关流。
                // CAS 收口：前置 RUNNING——若已被并发方标终态则不再覆盖（状态机单向性）
                if (!turnRepository.finishWithResult(turnId, ST_RUNNING, ST_SUCCEEDED,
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

            // 模型流式：delta 直接写 SSE 响应体（无落库、无频道），断线只影响展示不影响执行
            AtomicLong seq = new AtomicLong();
            List<ModelMessage> messages = new ArrayList<>();
            // 添加用户消息，系统提示词在harnessagent（agentRuntime）的init方法中；
            // SANITIZE 时传净化文本（D-G-2：turn.user_message 已存原文）
            String modelInput = guard.getAction() == GuardAction.SANITIZE
                    ? guard.getSanitizedText() : message;

            // 意图路由层（R3，design §3 插入点：守卫后、Runtime 前）。
            // 总开关关闭时短路直通（行为逐字节回退 R1）；寒暄短路命中时模板话术收口。
            // 与分离式（TurnServiceImpl）同一 IntentOrchestrationService，同一套判定语义。
            com.ai.agent.intent.IntentOrchestrationService.RoutingDecision decision = null;
            if (Boolean.TRUE.equals(properties.getAgent().getMultiAgent().getEnabled())) {
                IntentOrchestrationService.Outcome outcome = intentOrchestrationService.resolve(
                        tenantId, sessionId, turnId, identity.getUserId(), modelInput);
                IntentResult intentResult = outcome.intent();
                if (outcome.chitchatShort()) {
                    // 寒暄短路终态：SUCCEEDED，不调模型；SSE 推模板话术 + CHITCHAT_SHORTCUT。
                    // CAS 收口：前置 RUNNING，一次性写完意图/槽位/答复
                    if (!turnRepository.finishWithResult(turnId, ST_RUNNING, ST_SUCCEEDED,
                            outcome.chitchatReply(), null,
                            String.join(",", intentResult.tags()), "main", intentResult.orderNo(),
                            null, null, null, null, null)) {
                        return;
                    }
                    sendDelta(emitter, turnId, new AtomicLong(), outcome.chitchatReply(), clientGone);
                    sendTerminal(emitter, turnId, ST_SUCCEEDED, "CHITCHAT_SHORTCUT", clientGone);
                    emitter.complete();
                    log.info("寒暄短路终态（合并式）：turnId={} kind={}", turnId, outcome.chitchatKind());
                    return;
                }
                // 路由决策（tasks 4.2/4.3/4.4）：单标签直达领域 Agent / 主 Agent / 槽位门拦截
                decision = intentOrchestrationService.decideRoute(
                        tenantId, sessionId, turnId, identity.getUserId(), intentResult, modelInput);
                if (decision.gateBlocked()) {
                    // 槽位门拦截终态（tasks 4.4）：不启动 Agent、不调 MCP、无模型调用——
                    // SUCCEEDED（轮次职责=澄清已完成），SSE 推澄清话术 + ORDER_SLOT_GATE。
                    // CAS 收口：前置 RUNNING，澄清话术与意图/槽位一次写完
                    if (!turnRepository.finishWithResult(turnId, ST_RUNNING, ST_SUCCEEDED,
                            decision.gateReply(), null,
                            String.join(",", intentResult.tags()), decision.routedAgent(),
                            intentResult.orderNo(), null, null, null, null, null)) {
                        return;
                    }
                    sendDelta(emitter, turnId, new AtomicLong(), decision.gateReply(), clientGone);
                    sendTerminal(emitter, turnId, ST_SUCCEEDED, "ORDER_SLOT_GATE", clientGone);
                    emitter.complete();
                    log.info("槽位门澄清终态（合并式）：turnId={} tag={}",
                            turnId, intentResult.tags().get(0));
                    return;
                }
                // 意图结果落 turn 行（spec「意图与槽位落库」+ ROUTE 节点已由 decideRoute 记录）。
                // 非终态补充：只写路由三列，不碰 status（此刻轮次必然 RUNNING）
                turnRepository.annotateRouting(turnId, String.join(",", intentResult.tags()),
                        decision.routedAgent(), intentResult.orderNo());

                // ── 混合并行编排（R3 tasks 5.x）：混合开关开启时并行分支执行，
                //    关闭时落到下方主 Agent 串行（R1 行为回退）
                if (intentResult.isMixed() && Boolean.TRUE.equals(
                        properties.getAgent().getMultiAgent().getMixedIntentEnabled())) {
                    recordApprovedInput(turnId, sessionId, leaseToken, modelInput);
                    executeMixedSse(turnId, tenantId, sessionId, identity, modelInput,
                            intentResult, traceId, leaseToken, emitter, seq, clientGone);
                    return;
                }
            }

            recordApprovedInput(turnId, sessionId, leaseToken, modelInput);
            messages.add(ModelMessage.user(modelInput));
            // 调模型,流式调用 Agent，把 delta 直写 SSE 响应体，是流式的，一直流给前端。
            // 4.3 领域直达：路由决策给出领域 Agent 时走 streamDomain（同一会话键空间）
            ModelCallResult result = decision != null && decision.domainAgent() != null
                    ? agentRuntime.streamDomain(decision.domainAgent(),
                            identity.getTenantId(), identity.getUserId(), sessionId, turnId, leaseToken, messages,
                            delta -> sendDelta(emitter, turnId, seq, delta, clientGone))
                    : agentRuntime.streamPrimary(
                            identity.getTenantId(), identity.getUserId(), sessionId, turnId, leaseToken, messages,
                            delta -> sendDelta(emitter, turnId, seq, delta, clientGone));


//① 流走完了但 content 为空（思考型模型 token 预算太小会这样）；② 调用过程抛异常
            // tasks 2.10：CANCELLED → 落 INTERRUPTED 终态 + terminal(CANCELLED) + 关流。
            sessionLease.requireOwner(sessionId, leaseToken);
            boolean cancelled = "CANCELLED".equals(result.getFinishReason());
            if (cancelled) {
                // 取消终态 CAS 收口：前置 RUNNING；已上屏部分如实留档（answer=已生成文本）
                if (!turnRepository.finishWithResult(turnId, ST_RUNNING, ST_INTERRUPTED,
                        result.getText() == null ? "" : result.getText(), "用户取消",
                        null, null, null, null, null, null, null, null)) {
                    return;
                }
                sendTerminal(emitter, turnId, ST_INTERRUPTED, "CANCELLED", clientGone);
                emitter.complete();
                turnCancelService.clearCancel(turnId);
                log.info("合并式轮次取消终态：turnId={} tenantId={}", turnId, tenantId);
                return;
            }
            boolean success = !"FALLBACK".equals(result.getFinishReason())
                    && !"INPUT_TOKEN_BUDGET_EXCEEDED".equals(result.getFinishReason());
            // 输出复检（守卫增强 D-GM-3 拍板 A 案）：完整 answer 落库前过守卫——
            // 命中替换安全话术；复检失败放行（观测语义）。delta 已上屏不可撤回（已知边界），
            // 复检管落库/诊断/replay；差异由诊断 output_recheck 如实记录。
            String rawAnswer = result.getText();
            GuardDecision outputDecision = inputGuardService.decideOutput(rawAnswer);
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
            boolean finished = turnRepository.finishWithResult(turnId, ST_RUNNING,
                    success ? ST_SUCCEEDED : ST_FAILED,
                    finalAnswer,
                    success ? null : result.getFinishReason(),
                    null, null, null,
                    usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.modelCalls(),
                    recalledIdsCodec.encode(result.getRecalledMemoryIds()));
            if (!finished) {
                log.warn("合并式终态 CAS 未命中（状态已被并发方迁移）：turnId={}", turnId);
                return;
            }

            // 写 terminal 事件，合并式链路的收尾函数：往 SSE 连接上推最后一条 terminal 事件。表示这轮回复结束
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
            // R2 知识检索诊断收口（D-R2-6）：必须放在 finally 而不是各终态分支里——
            // ① 单标签轮与混合轮（join 之后）都在这里，此时写 detail_json 不会有并行分支并发写；
            // ② 覆盖正常/取消/异常全部路径，分支执行体 streamAgent 里一律不 flush
            //    （混合轮并行分支并发写会互相覆盖，putArray 是替换语义）。
            // unregister 兜底：flushTurn 已原子取走条目，这里再清一次只为覆盖
            // 「走到 flush 之前就异常」的极端路径，防止条目残留。
            // 必须在 TenantContext.clear() 之前：诊断落库依赖 MyBatis 租户拦截器读到的身份。
            try {
                knowledgeDiagnostics.flushTurn(turnId, tenantId, sessionId, identity.getUserId());
            } finally {
                knowledgeDiagnostics.unregister(turnId);
            }
            // 先停看门狗再释放租约，避免释放后续期一个已释放的租约
            if (leaseWatchdog != null) {
                leaseWatchdog.stop();
            }
            sessionLease.release(sessionId, leaseToken);
            rateLimiter.releaseTenantSlot(tenantId);
            TraceContext.clear();
            TenantContext.clear();
        }
    }

    /**
     * 混合并行编排执行（合并式，R3 tasks 5.1~5.5）：与分离式 executeMixedTurn 同语义，
     * 差异只在输出通道——子任务期间无 delta 直推，汇总完成后统一 final 直写 SSE 连接。
     *
     * <p>混合轮无 turn_event 落库（合并式链路本就不写事件表，spec 判据「turn_event 表
     * 两事件」按分离式链路验收；诊断树 SUBTASK 层级两链路一致落）。
     *
     * @param turnId       轮次 ID
     * @param tenantId     租户 ID
     * @param sessionId    会话 ID
     * @param identity     身份快照（分支线程恢复用）
     * @param modelInput   守卫后的用户消息
     * @param intentResult 意图结果（多标签）
     * @param traceId      提交时快照的 traceId
     * @param emitter      SSE 连接句柄
     * @param seq          连接内 delta 序号（final 事件复用）
     * @param clientGone   客户端断开标记
     */
    @SuppressWarnings("PMD.MethodTooLongRule")
    private void executeMixedSse(long turnId, Long tenantId, long sessionId,
                                TenantContext.Identity identity, String modelInput,
                                IntentResult intentResult, String traceId, String leaseToken,
                                SseEmitter emitter, AtomicLong seq, AtomicBoolean clientGone) {
        // 分支工具节点容器（tag → 工具节点，join 后统一落 SUBTASK 诊断）
        java.util.Map<String, List<java.util.Map<String, Object>>> branchTools =
                new java.util.concurrent.ConcurrentHashMap<>();

        com.ai.agent.MixedIntentOrchestrator.SubtaskExecutor executor = tag -> {
            // 分支线程身份与 trace 恢复（虚拟线程不复用请求上下文）
            TraceContext.setTraceId(traceId);
            TenantContext.set(identity.getTenantId(), identity.getUserId());
            try {
                // focusHint：告知分支只负责一项（对齐旧平台与分离式）
                String payload = "【系统提示：本轮识别到多个诉求，你只负责「"
                        + com.ai.agent.MixedIntentOrchestrator.labelFor(tag) + "」这一项；其他事项由别的专员并行处理，"
                        + "不要重复回答或编造其他领域的数据。若原句没有与你负责领域相关的可答信息，"
                        + "只回答「该项暂未查到结果」即可】\n" + modelInput;
                List<ModelMessage> msgs = new ArrayList<>();
                msgs.add(ModelMessage.user(payload));
                String branchSessionKey = sessionId + ":mix:" + tag;
                List<java.util.Map<String, Object>> sinkTarget = new java.util.ArrayList<>();
                ModelCallResult r;
                if (IntentCategory.isReserved(tag)) {
                    r = agentRuntime.streamPrimary(tenantId, identity.getUserId(), branchSessionKey,
                            turnId, leaseToken, msgs, piece -> { }, sinkTarget::addAll);
                } else {
                    io.agentscope.harness.agent.HarnessAgent domain = domainAgentRegistry.byTag(tag);
                    if (domain == null) {
                        throw new IllegalStateException("标签 " + tag + " 无领域 Agent 映射");
                    }
                    r = agentRuntime.streamDomain(domain, tenantId, identity.getUserId(), branchSessionKey,
                            turnId, leaseToken, msgs, piece -> { }, sinkTarget::addAll);
                }
                if (!sinkTarget.isEmpty()) {
                    branchTools.computeIfAbsent(tag, k -> new ArrayList<>()).addAll(sinkTarget);
                }
                return r.getText();
            } finally {
                TraceContext.clear();
                TenantContext.clear();
            }
        };

        // 观察者：合并式无 turn_event 基础设施，事件只记日志（与链路「不写事件表」定位一致）
        com.ai.agent.MixedIntentOrchestrator.SubtaskObserver observer =
                new com.ai.agent.MixedIntentOrchestrator.SubtaskObserver() {
                    @Override
                    public void onStart(String tag) {
                        // 分支启动日志即观测（不落 turn_event——本链路无事件基础设施）
                        log.info("混合轮分支启动（合并式）：turnId={} tag={}", turnId, tag);
                    }

                    @Override
                    public void onFinish(com.ai.agent.MixedIntentOrchestrator.SubtaskOutcome outcome) {
                        log.info("混合轮分支完成（合并式）：turnId={} tag={} status={} elapsedMs={}",
                                turnId, outcome.tag(),
                                com.ai.agent.MixedIntentOrchestrator.statusOf(outcome), outcome.elapsedMs());
                    }
                };

        // 并行执行（编排器含超时/降级/截断/指标，永不抛异常）
        com.ai.agent.MixedIntentOrchestrator.MergeResult merged =
                mixedOrchestrator.orchestrate(intentResult, modelInput, executor, observer);

        // join 汇合后串行落 SUBTASK 诊断层级（两链路诊断行为一致）
        List<com.ai.agent.MixedIntentOrchestrator.BranchRecord> records = new ArrayList<>();
        for (com.ai.agent.MixedIntentOrchestrator.SubtaskOutcome o : merged.outcomes()) {
            records.add(new com.ai.agent.MixedIntentOrchestrator.BranchRecord(
                    o.tag(), com.ai.agent.MixedIntentOrchestrator.statusOf(o), o.elapsedMs(),
                    o.answer(), o.failure(), branchTools.get(o.tag())));
        }
        // 时间口径：墙钟并集写 total_ms、累计和写 timing 节点（spec 并行阶段时间口径）
        diagnosticRecorder.recordSubtasks(turnId, tenantId, sessionId,
                identity.getUserId(), records, merged.wallClockMs(), merged.cumulativeMs());

        // tasks 2.10：混合轮取消——join 后查 turn 级标志，已取消则整轮落 INTERRUPTED，
        // 不再推 final 汇总答复（各分支的 SDK 中断已由广播触发）。
        sessionLease.requireOwner(sessionId, leaseToken);
        if (turnCancelService.isCancelled(turnId)) {
            // 混合轮取消终态 CAS 收口：前置 RUNNING，answer 置空（不推汇总答复）
            if (!turnRepository.finishWithResult(turnId, ST_RUNNING, ST_INTERRUPTED,
                    "", "用户取消", null, null, null, null, null, null, null, null)) {
                return;
            }
            sendTerminal(emitter, turnId, ST_INTERRUPTED, "CANCELLED", clientGone);
            emitter.complete();
            turnCancelService.clearCancel(turnId);
            log.info("合并式混合轮取消终态：turnId={} tenantId={}", turnId, tenantId);
            return;
        }

        // 汇总文本输出守卫一次 + 终态收口
        GuardDecision outputDecision = inputGuardService.decideOutput(merged.answer());
        String finalAnswer = outputDecision.getAction() == GuardAction.BLOCK
                ? properties.getGuard().getBlockText() : PiiPatterns.mask(merged.answer());
        diagnosticRecorder.recordOutputNode(turnId, tenantId, sessionId,
                identity.getUserId(), outputDecision, merged.answer());
        guardWordLibraryService.recordHits(turnId, "OUTPUT", outputDecision.getHits());

        // token 计量（tasks 3.4）：混合分支按同一 turnId 累加，收口读一次快照同源双写
        TokenUsageService.UsageSnapshot usage = tokenUsageService.snapshot(turnId);
        diagnosticRecorder.recordUsage(turnId, usage.inputTokens(), usage.outputTokens(),
                usage.totalTokens(), usage.callDetails());
        // 混合轮终态 CAS 收口：前置 RUNNING；routed_agent 已在意图落库时写 mixed
        boolean finished = turnRepository.finishWithResult(turnId, ST_RUNNING, ST_SUCCEEDED,
                finalAnswer, null, null, null, null,
                usage.inputTokens(), usage.outputTokens(),
                usage.totalTokens(), usage.modelCalls(), null);
        if (!finished) {
            log.warn("混合轮终态 CAS 未命中（状态已被并发方迁移）：turnId={}", turnId);
            return;
        }

        agentRuntime.rememberMixedAnswer(tenantId, identity.getUserId(), sessionId, leaseToken, modelInput, finalAnswer);
        // 子任务期间无 delta，汇总完成统一 final（合并式直写 SSE）
        sendDelta(emitter, turnId, seq, finalAnswer, clientGone);
        sendTerminal(emitter, turnId, ST_SUCCEEDED,
                merged.allFailed() ? "MIXED_ALL_DEGRADED" : "MIXED_MERGED", clientGone);
        emitter.complete();
        log.info("混合轮终态（合并式）：turnId={} 分支 {}/{} 成功", turnId, merged.succeeded(),
                merged.succeeded() + merged.failed());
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
        } catch (Exception e) {
            clientGone.set(true);
        }
    }

    /** 写 terminal 事件。 */
    private void sendTerminal(SseEmitter emitter, long turnId, String status,
                              String finishReason, AtomicBoolean clientGone) {
        if (clientGone.get()) {
            return;
        }
        try {
            String payload = String.format("{\"status\":\"%s\",\"finishReason\":\"%s\"}", status, finishReason);
            emitter.send(SseEmitter.event().name("terminal")
                    .data(new com.ai.dto.TurnEvent(turnId, 0L, TurnEvent.TYPE_TERMINAL, payload)));
        } catch (Exception e) {
            clientGone.set(true);
        }
    }

    /** 执行池拒绝等场景的静默失败收口：只落库终态，不动 SSE（流尚未开始）。 */
    private boolean failTurnQuietly(long turnId, String reason) {
        try {
            // CAS 兜底收口：PENDING/RUNNING 皆可标 FAILED（调用场景是任务没跑或半途异常）。
            // 两次尝试的 expect 不同：先把 PENDING 标掉，再把 RUNNING 标掉——
            // 总有一次命中真实状态；都未命中说明已被并发方收口，保持其终态不覆盖
            return turnRepository.transitionTo(turnId, ST_PENDING, ST_FAILED)
                    || turnRepository.finishWithResult(turnId, ST_RUNNING, ST_FAILED,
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
