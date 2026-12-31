package com.ai.agent.intent.v2;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.config.AiCsProperties;
import com.ai.entity.Session;
import com.ai.entity.Turn;
import com.ai.repository.SessionRepository;
import com.ai.repository.TurnRepository;
import com.ai.service.SessionLease;
import java.util.function.BooleanSupplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 两条链路的共享接续入口。只有创建和终态提交占用会话行锁，不跨模型或工具调用持有事务。
 * 所有读写显式绑定同一主体，Redis 失联时不继续派发。
 * @author ai-cs-platform
 */
@Component
@RequiredArgsConstructor
public class RouteCoordinator {
    private static final java.util.Set<String> ACTIVE = java.util.Set.of("PENDING", "RUNNING");
    private final SessionRepository sessions;
    private final TurnRepository turns;
    private final SessionLease lease;
    private final com.ai.repository.CompletionRepository completions;
    private final com.ai.config.DiagnosticSettings diagnostics;
    private final AiCsProperties properties;
    private final DomainCatalog catalog;

    /** @param turn 经过归属检查的待受理轮次 @param token 当前租约令牌 */
    @Transactional(rollbackFor = Exception.class)
    public void admit(Turn turn, String token) {
        long session = turn.getSessionId();
        // 在会话行锁内复核，防止另一个标签页已关闭会话后继续追加。已受理轮次仍可正常收口。
        Session locked = checkOwned(turn.getTenantId(), turn.getUserId(), session, token);
        if (!Session.STATUS_ACTIVE.equals(locked.getStatus())) {
            throw new BizException(ErrorCode.SESSION_CLOSED);
        }
        Turn prior = turns.previousRoute(turn.getTenantId(), turn.getUserId(), session, Long.MAX_VALUE);
        if (prior != null && ACTIVE.contains(prior.getStatus())) {
            // 新实例已持有当前租约。短暂乱序继续拒绝，超期悬挂轮次只落失败，禁止重派。
            if (!turns.expireRoute(prior.getId(), properties.getCapacity().getSessionLeaseTtlMs())) {
                throw new BizException(ErrorCode.SESSION_BUSY);
            }
            // 紧邻前驱可能先于定时补偿被 V2 收口。沿用 V2 判定，在同一事务登记待交付进度。
            if (prior.getExecutionId() != null) {
                completions.register(prior.getId(), prior.getExecutionId(), diagnostics.isCapture());
            }
            lease.requireOwner(session, token);
        }
        if (!turns.save(turn)) {
            throw new BizException(ErrorCode.INTERNAL_ERROR);
        }
    }

    /** @param write 仅执行当前轮终态 CAS @return 失租、迟到或已终态时不得发布成功答复 */
    @Transactional(rollbackFor = Exception.class)
    public boolean finish(long tenant, String user, long session, long turn, String token, BooleanSupplier write) {
        checkOwned(tenant, user, session, token);
        Turn latest = turns.previousRoute(tenant, user, session, Long.MAX_VALUE);
        return latest != null && latest.getId() == turn && write.getAsBoolean();
    }

    /** 双重检查用于防止等锁过程中执行权过期。 */
    private Session checkOwned(long tenant, String user, long session, String token) {
        Session locked = sessions.lockOwned(tenant, user, session);
        if (locked == null) {
            throw new BizException(ErrorCode.SESSION_BUSY);
        }
        lease.requireOwner(session, token);
        return locked;
    }

    /** @return 当前轮独占的决策上下文。只接受直接前驱与已验证的来源指针。 */
    public RouteRun open(long tenant, String user, long session, long turn, Long replyTo, String input, String token) {
        lease.requireOwner(session, token);
        Turn prior = turns.previousRoute(tenant, user, session, turn);
        RouteSnapshot state = prior != null && "SUCCEEDED".equals(prior.getStatus())
                ? RouteSnapshot.decode(prior.getRouteSnapshot(), System.currentTimeMillis(), catalog) : null;
        String focus = null;
        if (state != null && state.originTurn() != null) {
            String approved = state.originTurn() <= prior.getId()
                    ? turns.approvedSource(tenant, user, session, state.originTurn()) : null;
            if (approved != null) {
                RouteEvidence source = new RouteEvidence(approved, catalog);
                focus = source.resolve(state.domain(), state.originRef());
            }
            if (focus == null) {
                state = null;
            }
        }
        return new RouteRun(turn, input, state, focus, prior != null && prior.getId().equals(replyTo),
                properties.getAgent(), catalog, () -> lease.requireOwner(session, token));
    }
}
