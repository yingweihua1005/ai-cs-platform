package com.ai.service;

import com.ai.common.TenantContext;
import com.ai.config.DiagnosticSettings;
import com.ai.diagnostic.TurnTrace;
import com.ai.entity.Turn;
import com.ai.knowledge.KnowledgeDiagnostics;
import com.ai.repository.CompletionRepository;
import com.ai.repository.TurnRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 两个 HTTP 入口共用的终态协调。参与路由器现有事务，提交成功后才允许封存。
 * 只有快照写失败可降级，业务进度无法提交时仍由原链路拒绝。
 * @author ai-cs-platform
 */
@Service
@Slf4j
public class TurnCompletion {
    /** 成功完成且具有正式答复的轮次。 */
    private static final String SUCCEEDED = "SUCCEEDED";
    private static final String INTERRUPTED = "INTERRUPTED";
    /** 总等待中给线程唤醒、取消和告警留出十分之一，不能把整个期限交给阻塞等待。 */
    private static final int RELEASE_DIVISOR = 10;
    private final io.micrometer.core.instrument.Counter savedWrites;
    private final io.micrometer.core.instrument.Counter unconfirmedWrites;
    private final io.micrometer.core.instrument.Timer persistenceTime;
    private final long waitNanos;
    private final DiagnosticSettings settings;
    private final MeterRegistry metrics;
    private final CompletionRepository repository;
    private final TurnRepository turns;
    private final com.ai.repository.EvalTrialRepository evaluationTrials;
    private final KnowledgeDiagnostics knowledge;
    private final SessionLease leases;
    private final ModelMessageStore messages;
    private final com.ai.config.AiCsProperties config;
    private final TurnEventPublisher publisher;
    private final TransactionTemplate transaction;
    private final ThreadPoolExecutor writers;
    private final java.util.concurrent.atomic.AtomicLong pending;
    private final java.util.concurrent.atomic.AtomicLong oldest;
    private final AtomicLong exhausted;
    private final AtomicLong snapshots;
    private final AtomicLong deliveries;
    private final AtomicLong lastRecovery;

    /** 容量在启动时固定，满载拒绝，禁止回退到调用线程执行无界 SQL。 */
    public TurnCompletion(DiagnosticSettings settings, MeterRegistry metrics, CompletionRepository repository,
                          TurnRepository turns, KnowledgeDiagnostics knowledge, TransactionTemplate transaction,
                          TurnEventPublisher publisher, SessionLease leases, com.ai.config.AiCsProperties config,
                          ModelMessageStore messages, com.ai.repository.EvalTrialRepository evaluationTrials) {
        this.evaluationTrials = evaluationTrials;
        this.messages = messages;
        this.leases = leases;
        this.config = config;
        this.publisher = publisher;
        this.settings = settings;
        this.metrics = metrics;
        long budget = TimeUnit.MILLISECONDS.toNanos(settings.getWaitMs());
        waitNanos = budget - budget / RELEASE_DIVISOR;
        savedWrites = metrics.counter("aics.diagnostic.write", "result", "saved");
        unconfirmedWrites = metrics.counter("aics.diagnostic.write", "result", "unconfirmed");
        persistenceTime = metrics.timer("aics.diagnostic.write.time");
        this.repository = repository;
        this.turns = turns;
        this.knowledge = knowledge;
        this.transaction = transaction;
        writers = new ThreadPoolExecutor(settings.getWriters(), settings.getWriters(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(settings.getQueue()), Thread.ofPlatform().name("diagnostic-write-", 0).factory());
        // 仪表仅保留共享库最近一次采样，不参与调度与领取。
        pending = metrics.gauge("aics.diagnostic.pending", new java.util.concurrent.atomic.AtomicLong());
        oldest = metrics.gauge("aics.diagnostic.oldest.seconds", new java.util.concurrent.atomic.AtomicLong());
        exhausted = metrics.gauge("aics.diagnostic.exhausted", new java.util.concurrent.atomic.AtomicLong());
        snapshots = metrics.gauge("aics.diagnostic.snapshots.pending", new AtomicLong());
        deliveries = metrics.gauge("aics.diagnostic.deliveries.pending", new AtomicLong());
        lastRecovery = metrics.gauge("aics.diagnostic.recovery.timestamp", new AtomicLong());
        // 预先注册零值，确保首次故障在抓取窗口内也有可比较的基线。
        metrics.counter("aics.diagnostic.recovered");
        metrics.counter("aics.diagnostic.delivery.retry");
        metrics.counter("aics.diagnostic.orphans");
        metrics.counter("aics.diagnostic.late");
        metrics.counter("aics.diagnostic.truncated");
        metrics.counter("aics.diagnostic.recovery.failed");
        metrics.gauge("aics.diagnostic.queue", writers, pool -> pool.getQueue().size());
    }

    /** 受理时分配执行代次，旧模式不启用新版进度协议。 */
    public void prepare(Turn turn, String mode) {
        if (settings.isEnabled()) {
            turn.setExecutionId(UUID.randomUUID().toString());
            turn.setDeliveryMode(mode);
        }
    }

    /** 排队与真实执行分开计时，将作用域寿命限制于当前工作项。 */
    public Runnable task(Turn turn, long accepted, long begin, long end, Runnable work) {
        if (turn.getExecutionId() == null) {
            return work;
        }
        TurnTrace trace = new TurnTrace(turn, accepted, settings, metrics);
        trace.admission(begin, end);
        // 保存执行时的配置事实。历史查询不能用当前进程开关反推旧轮次。
        trace.merge(turn.getId(), root -> root.put("knowledgeEnabled",
                Boolean.TRUE.equals(config.getKnowledge().getEnabled())));
        var queued = trace.root().child("QUEUE", "执行队列");
        return () -> {
            queued.finish("OK", "工作线程已接收");
            try (var scope = trace.root().enter()) {
                work.run();
            }
        };
    }

    /** 看门狗也需要显式上下文，不承担身份传播。 */
    public Runnable bind(Runnable work) {
        var span = TurnTrace.current();
        return () -> {
            try (var scope = span.enter()) {
                work.run();
            }
        };
    }

    /** PENDING 拒绝与运行中失败均走完整终态写入。 */
    public boolean finishWithResult(long id, String expected, String status, String answer, String error,
            String intent, String agent, String slot, Integer input, Integer output, Integer total,
            Integer calls, String memory) {
        return finishWithResult(id, expected, status, answer, error, intent, agent, slot, input, output,
                total, calls, memory, null);
    }

    /** 先赢得业务 CAS 再登记唯一进度，V2 快照仍由原有仓储一次写入。 */
    public boolean finishWithResult(long id, String expected, String status, String answer, String error,
            String intent, String agent, String slot, Integer input, Integer output, Integer total,
            Integer calls, String memory, String route) {
        BooleanSupplier update = () -> turns.finishWithResult(id, expected, status, answer, error,
                intent, agent, slot, input, output, total, calls, memory, route);
        if (!settings.isEnabled()) {
            return update.getAsBoolean();
        }
        TurnTrace trace = TurnTrace.current().trace();
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            var commit = TurnTrace.current().child("COMMIT", "提交轮次结果")
                    .attr("hasSnapshot", route != null);
            if (!update.getAsBoolean()) {
                commit.finish("FAILED", "终态已变更，本次未提交");
                return false;
            }
            Turn turn = turns.getById(id);
            // 补偿线程没有原始 HTTP 请求，按实际终态行区分两类轮次。
            boolean offline = config.getEvaluation().isEnabled() && config.getEvaluation().reserved(turn.getTenantId());
            if (offline) {
                evaluationTrials.terminal(turn.getTenantId(), id, status);
            } else if (trace != null && SUCCEEDED.equals(status)) {
                // 普通会话证据和成功终态一起提交，评测专用租户仍沿用原签名回执。
                String evidence = trace.evidence();
                if (evidence != null) {
                    turns.storeEvidence(id, evidence);
                }
            }
            String generation = trace == null ? turn.getExecutionId() : trace.generation();
            repository.register(id, generation, settings.isCapture());
            if (settings.isCapture() && trace != null) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        commit.finish("OK", "答复与轮次状态已提交");
                        persist(turn, trace);
                    }
                });
            }
            return true;
        }));
    }

    /** 等待包括排队时间。事务提交不明时由共享进度复核，不能重做问答。 */
    private void persist(Turn turn, TurnTrace trace) {
        long start = System.nanoTime();
        Future<?> work = null;
        try {
            knowledge.flushTurn(turn.getId(), turn.getTenantId(), turn.getSessionId(), turn.getUserId());
            String approved = INTERRUPTED.equals(turn.getStatus()) ? "" : turn.getAnswer();
            TurnTrace.Snapshot value = trace.seal(turn.getStatus(), approved);
            work = writers.submit(() -> {
                TenantContext.set(turn.getTenantId(), turn.getUserId());
                try {
                    if (repository.save(turn.getId(), 0, value, settings.getRetentionDays())) {
                        savedWrites.increment();
                        messages.save(turn.getId(), trace);
                    }
                } finally {
                    TenantContext.clear();
                }
            });
            work.get(Math.max(0, waitNanos - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
        } catch (Exception failure) {
            if (work != null) {
                work.cancel(true);
            }
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            unconfirmedWrites.increment();
            metrics.counter("aics.diagnostic.write.failure", "reason", writeReason(failure)).increment();
            log.warn("诊断写入未确认，保留补偿进度 turnId={} cause={}", turn.getId(), failure.getClass().getSimpleName());
        } finally {
            persistenceTime.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    /** 仅导出固定原因，详细异常可能含用户数据，不能作为指标标签。 */
    private static String writeReason(Exception failure) {
        if (failure instanceof java.util.concurrent.TimeoutException) {
            return "timeout";
        }
        if (failure instanceof java.util.concurrent.RejectedExecutionException) {
            return "saturated";
        }
        return failure instanceof InterruptedException ? "interrupted" : "persistence";
    }

    /** 旧协议保留逐帧发送。新版由进度锁保护的终态事务统一生成正文。 */
    public void legacyAnswer(long id, long tenant, String answer) {
        if (!settings.isEnabled()) {
            publisher.publish(id, tenant, com.ai.dto.TurnEvent.TYPE_DELTA, answer);
        }
    }

    /** 分离式通知，发布失败保留原进度供补偿，不覆盖业务结果。 */
    public void terminal(long id, long tenant, String payload) {
        if (!settings.isEnabled()) {
            publisher.publish(id, tenant, com.ai.dto.TurnEvent.TYPE_TERMINAL, payload);
            return;
        }
        try {
            for (var event : repository.prepareDelivery(id, payload)) {
                publisher.publishCommitted(event);
                if (com.ai.dto.TurnEvent.TYPE_DELTA.equals(event.getType())) {
                    wrote(id, event.getPayload());
                }
            }
            repository.delivered(id, "PUBLISHED");
        } catch (RuntimeException failure) {
            log.warn("终态通知待重试 turnId={} cause={}", id, failure.getClass().getSimpleName());
            metrics.counter("aics.diagnostic.delivery.retry").increment();
        }
    }

    /** 只补数据库可证实的事实，不创建新的业务执行。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${aics.diagnostics.recovery-ms:15000}")
    public void recover() {
        if (!settings.isEnabled()) {
            return;
        }
        try {
            recoverBatch();
            lastRecovery.set(java.time.Instant.now().getEpochSecond());
        } catch (RuntimeException failure) {
            metrics.counter("aics.diagnostic.recovery.failed").increment();
            log.warn("补偿扫描未完成，等待下次调度 type={}", failure.getClass().getSimpleName());
        }
    }

    /** 完整批次成功后才能推进采样水位，避免把数据库失联误报为没有积压。 */
    private void recoverBatch() {
        recoverDeliveries();
        recoverStale();
        for (Turn turn : repository.due(settings.getBatch())) {
            TenantContext.set(turn.getTenantId(), turn.getUserId());
            long id = turn.getId();
            try {
                long version = repository.claim(id);
                if (version == 0) {
                    continue;
                }
                var minimum = TurnTrace.recoverySnapshot();
                if (repository.save(id, version, minimum, settings.getRetentionDays())) {
                    metrics.counter("aics.diagnostic.recovered").increment();
                }
            } catch (RuntimeException failure) {
                log.warn("诊断进度接管未完成 turnId={} cause={}", id, failure.getClass().getSimpleName());
            } finally {
                TenantContext.clear();
            }
        }
        repository.expire(settings.getBatch());
        var backlog = repository.backlog();
        pending.set(backlog.get("pending").longValue());
        snapshots.set(backlog.get("snapshots").longValue());
        deliveries.set(backlog.get("deliveries").longValue());
        oldest.set(backlog.get("oldest").longValue());
        exhausted.set(backlog.get("exhausted").longValue());
        if (exhausted.get() > 0) {
            log.error("终态进度重试耗尽，需人工核对 count={}", exhausted.get());
        }
    }

    /** 优先补已提交结果的交付，不等待故障诊断写入，也不消耗其领取预算。 */
    private void recoverDeliveries() {
        for (Turn turn : repository.dueDeliveries(settings.getBatch())) {
            TenantContext.set(turn.getTenantId(), turn.getUserId());
            long id = turn.getId();
            try {
                if (!repository.claimDelivery(id)) {
                    continue;
                }
                if ("SPLIT".equals(turn.getDeliveryMode())) {
                    terminal(id, turn.getTenantId(),
                            "{\"status\":\"" + turn.getStatus() + "\",\"finishReason\":\"RECOVERED\"}");
                } else {
                    repository.delivered(id, "UNKNOWN");
                }
            } catch (RuntimeException failure) {
                log.warn("交付接管未完成 turnId={} cause={}", id, failure.getClass().getSimpleName());
            } finally {
                TenantContext.clear();
            }
        }
    }

    /** 原进程未提交即退出时，等租约确实释放后只标中断，不重放业务。 */
    private void recoverStale() {
        var ttl = java.time.Duration.ofMillis(config.getCapacity().getSessionLeaseTtlMs());
        for (Turn turn : repository.stale(Math.max(1, ttl.toSeconds()), settings.getBatch())) {
            TenantContext.set(turn.getTenantId(), turn.getUserId());
            try {
                String token = leases.tryAcquire(turn.getSessionId(), ttl);
                if (token == null) {
                    continue;
                }
                try {
                    leases.requireOwner(turn.getSessionId(), token);
                    if (finishWithResult(turn.getId(), turn.getStatus(), "INTERRUPTED", "", "EXECUTION_LOST",
                            null, null, null, null, null, null, null, null)) {
                        metrics.counter("aics.diagnostic.orphans").increment();
                    }
                } finally {
                    leases.release(turn.getSessionId(), token);
                }
            } catch (RuntimeException failure) {
                log.warn("超期轮次未收口 turnId={} cause={}", turn.getId(), failure.getClass().getSimpleName());
            } finally {
                TenantContext.clear();
            }
        }
    }

    /** 原进程本次真实写出后记录，重放和补偿不计首段。 */
    public void wrote(long id, String text) {
        var trace = TurnTrace.current().trace();
        if (trace != null && text != null && !text.isBlank()) {
            try {
                repository.firstWrite(id, trace.elapsed());
            } catch (RuntimeException failure) {
                log.warn("首段时间未确认 turnId={}", id);
            }
        }
    }

    /** 历史重放不改变初次交付事实。 */
    public void sent(long id, boolean disconnected) {
        if (settings.isEnabled()) {
            try {
                repository.delivered(id, disconnected ? "DISCONNECTED" : "WRITTEN");
            } catch (RuntimeException failure) {
                log.warn("当前连接交付进度未确认 turnId={}", id);
            }
        }
    }

    /** 进程退出后未完成项由其他副本领取。 */
    @PreDestroy
    public void stop() {
        writers.shutdown();
    }
}
