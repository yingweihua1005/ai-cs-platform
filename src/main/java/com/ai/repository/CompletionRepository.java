package com.ai.repository;

import com.ai.diagnostic.TurnTrace;
import com.ai.entity.Turn;
import com.ai.dto.TurnEvent;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ai.mapper.CompletionMapper;
import java.util.List;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 业务进度与可丢失的快照分开提交，避免观测故障回滚用户答复。
 * @author ai-cs-platform
 */
@Repository
public class CompletionRepository extends BaseRepository<com.ai.entity.TurnCompletionRecord> {
    private static final String DISABLED = "DISABLED";
    private static final String PENDING = "PENDING";
    private static final String RECOVERED = "RECOVERED";
    private static final String SAVED = "SAVED";
    private static final String INTERRUPTED = "INTERRUPTED";
    private static final String PUBLISHED = "PUBLISHED";
    private final TurnEventRepository events;
    private final TurnRepository turns;
    private final CompletionMapper mapper;
    /** 零表示普通入口，排除已登记的评测租户。正数仅处理该评测租户。 */
    private final long scope;
    private final com.ai.config.DiagnosticWritePool writes;

    /** 构造器注入，基础 CRUD 与定制查询均在仓储中封装。 */
    public CompletionRepository(CompletionMapper mapper, com.ai.config.DiagnosticWritePool writes,
                                TurnEventRepository events, TurnRepository turns,
                                com.ai.config.AiCsProperties properties) {
        super(mapper);
        this.mapper = mapper;
        var evaluation = properties.getEvaluation();
        this.scope = evaluation.isEnabled() ? evaluation.getTenantId() : 0;
        this.writes = writes;
        this.events = events;
        this.turns = turns;
    }

    /** 只能在终态事务内登记，代次不匹配整体回滚。 */
    public void register(long id, String generation, boolean capture) {
        if (mapper.register(id, generation, capture ? PENDING : DISABLED) != 1) {
            throw new IllegalStateException("轮次执行权已失效");
        }
    }

    /** 按版本竞争唯一写权，重投不覆盖旧数据。 */
    public boolean save(long id, long version, TurnTrace.Snapshot value, int days) {
        try (var session = writes.open()) {
            var writer = session.getMapper(CompletionMapper.class);
            // 先写详情，避免诊断表锁等待时占用业务通知进度行的写锁。
            if (writer.insertSnapshot(id, value, version == 0, days) != 1) {
                return false;
            }
            if (writer.snapshot(id, version, version == 0 ? SAVED : RECOVERED) == 0) {
                throw new IllegalStateException("诊断写入代次已经变化");
            }
            session.commit();
            return true;
        } catch (java.sql.SQLException unavailable) {
            throw new IllegalStateException("诊断连接不可用", unavailable);
        }
    }

    /**
     * 进度行锁串行化同轮的原进程和接管者。当前协议在输出守卫后只发一条完整正文。
     * 崩溃补发只取已经提交的业务答案，禁止把中断时未经审核的部分文本发送给客户。
     * @param id 已经胜出的业务轮次
     * @param payload 终态说明，已持久化的事件优先
     * @return 待通知的有序事件，已交付则为空
     */
    @Transactional(rollbackFor = Exception.class, timeout = 3)
    public List<TurnEvent> prepareDelivery(long id, String payload) {
        var progress = mapper.lockDelivery(id);
        if (progress == null) {
            throw new IllegalStateException("分离式交付进度缺失");
        }
        if (PUBLISHED.equals(progress.getDeliveryState())) {
            return List.of();
        }
        Turn turn = turns.getById(id);
        if (turn == null || !progress.getExecutionId().equals(turn.getExecutionId())) {
            throw new IllegalStateException("轮次执行权已经变更");
        }
        var previous = events.list(Wrappers.<com.ai.entity.TurnEvent>lambdaQuery()
                .eq(com.ai.entity.TurnEvent::getTurnId, id).orderByAsc(com.ai.entity.TurnEvent::getSeq));
        List<TurnEvent> result = new java.util.ArrayList<>();
        long seq = 0;
        for (var entry : previous) {
            seq = entry.getSeq();
            if (TurnEvent.TYPE_DELTA.equals(entry.getType()) || TurnEvent.TYPE_TERMINAL.equals(entry.getType())) {
                result.add(new TurnEvent(id, seq, entry.getType(), entry.getPayload()));
            }
            if (TurnEvent.TYPE_TERMINAL.equals(entry.getType())) {
                return result;
            }
        }
        if (result.isEmpty() && !INTERRUPTED.equals(turn.getStatus()) && turn.getAnswer() != null
                && !turn.getAnswer().isBlank()) {
            result.add(append(turn, ++seq, TurnEvent.TYPE_DELTA, turn.getAnswer()));
        }
        if (progress.getTerminalSeq() == null) {
            if (mapper.reserve(id, ++seq) != 1) {
                throw new IllegalStateException("无法预留终态序号");
            }
        } else {
            seq = progress.getTerminalSeq();
        }
        result.add(append(turn, seq, TurnEvent.TYPE_TERMINAL, payload));
        return result;
    }

    /** 正文和终态同一事务，不截断合法答复。 */
    private TurnEvent append(Turn turn, long seq, String type, String payload) {
        var row = new com.ai.entity.TurnEvent();
        row.setTenantId(turn.getTenantId());
        row.setTurnId(turn.getId());
        row.setSeq(seq);
        row.setType(type);
        row.setPayload(payload);
        if (!events.save(row)) {
            throw new IllegalStateException("终态事件未写入");
        }
        return new TurnEvent(turn.getId(), seq, type, payload);
    }

    /** 已交付时不允许旧回调再次覆盖状态。 */
    public void delivered(long id, String state) {
        mapper.delivered(id, state);
    }

    /** 监控只读共享进度，跨实例面板聚合时按最大值计算。 */
    public java.util.Map<String, Number> backlog() {
        var all = mapper.backlog(0);
        if (scope > 0) {
            // 数量相加，最久等待取较大值，避免混合单位。
            mapper.backlog(scope).forEach((key, value) -> all.merge(key, value, (left, right) ->
                    "oldest".equalsIgnoreCase(key) ? Math.max(left.longValue(), right.longValue())
                            : left.longValue() + right.longValue()));
        }
        return all;
    }

    /** 每条通道独享一批扫描名额，避免一侧积压使另一侧永远排不到。 */
    private List<Turn> candidates(java.util.function.LongFunction<List<Turn>> scan) {
        List<Turn> ordinary = scan.apply(0);
        if (scope > 0) {
            ordinary.addAll(scan.apply(scope));
        }
        return ordinary;
    }

    /** 领取候选，不在扫描时占用行锁。 */
    public List<Turn> due(int size) {
        return candidates(tenant -> mapper.due(size, tenant));
    }

    /** 不持有跨网络事务，认领失败交给胜出副本。 */
    @Transactional(rollbackFor = Exception.class)
    public long claim(long id) {
        return mapper.claim(id) == 1 ? mapper.version(id) : 0;
    }

    /** 交付与快照分别按索引领取，任何一边耗尽不影响另一边。 */
    public List<Turn> dueDeliveries(int size) {
        return candidates(tenant -> mapper.dueDeliveries(size, tenant));
    }

    /** 相同轮次只允许一个副本进入当前重投周期。 */
    public boolean claimDelivery(long id) {
        return mapper.claimDelivery(id) == 1;
    }

    /** 读取超期候选，调用方按租约复核。 */
    public List<Turn> stale(long seconds, int size) {
        return candidates(tenant -> mapper.stale(seconds, size, tenant));
    }

    /** 只写首次外发时间。 */
    public void firstWrite(long id, long elapsed) {
        mapper.firstWrite(id, elapsed);
    }

    /** 清理过期诊断摘要。 */
    public int expire(int size) {
        return mapper.expire(size, 0) + (scope > 0 ? mapper.expire(size, scope) : 0);
    }
}
