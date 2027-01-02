package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.RedisKeys;
import com.ai.common.TenantContext;
import com.ai.config.DiagnosticSettings;
import com.ai.diagnostic.SafeSummary;
import com.ai.diagnostic.LegacyDiagnostic;
import com.ai.dto.DiagnosticView;
import com.ai.repository.DiagnosticQueryRepository;
import com.ai.service.DiagnosticQueryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * 每次按可信身份复核授权。Redis 负责跨实例配额，本地信号量仅保护本实例查询连接。
 * @author ai-cs-platform
 */
@Slf4j
@Service
public class DiagnosticQueryServiceImpl implements DiagnosticQueryService {
    private static final String PARTIAL = "PARTIAL";
    private static final String COMPLETENESS = "completeness";
    private static final String INTERRUPTED = "INTERRUPTED";
    private static final String BRANCH_ID = "branchId";
    private static final String REQUEST_TRACE = "requestTraceId";
    private static final String TRACE_PATTERN = "[a-fA-F0-9]{32}";
    private static final String DOCUMENT_ID = "documentId";
    private static final String CHUNK_ID = "chunkId";
    private static final String BURST_WINDOW = "2000";
    private static final String KEY_SEPARATOR = ":";
    private static final int USER_BURST = 6;
    private static final int MAX_PAGE = 1000;
    private static final int MAX_SIZE = 50;
    private static final int MAX_DAYS = 31;
    private static final int MAX_DEPTH = 12;
    private static final int MAX_ITEMS = 160;
    private static final Set<String> STATES = Set.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "INTERRUPTED");
    private static final Set<String> KEYS = Set.of("schemaVersion", REQUEST_TRACE, COMPLETENESS, "truncated", "dropped",
            "firstModelTextMs", "firstWriteMs", "totalMs", "nodes", "seq", "parentSeq", "type", "name",
            "branchId", "startOffsetMs", "elapsedMs", "status", "note", "attributes", "reasonCode", "input",
            "output", "cached", "messages", "availableTools", "query", "callId", "selectedBy", "model",
            "choiceSeq", "count", "hits", "blocks", "citation", DOCUMENT_ID, CHUNK_ID, "modelVisible", "confidence",
            "blockCount", "droppedBlocks", "intent", "historyTurns", "memoryCount", "modelSeq", "limit", "restored", "removed", "references", "candidates",
            "block", "state", "guard", "action", "review", "content_review", "verdict", "latencyMs",
            "output_recheck", "routeV2", "hasSnapshot", "reason", "tools", "tool", "elapsed_ms", "knowledge",
            "outcome", "decision", "attempts", "incomplete", "usage", "total", "calls", "stage", "durations", "wallMs",
            "cumulativeMs", "MODEL", "RAG", "MCP", "GUARD", "HTTP", "SMALL_MODEL", "answerType", "knowledgeEnabled",
            "intentProvided", "domain", "relation", "attempt", "topK", "budget", "timeoutMs", "httpStatus", "receiptCheck", "verified",
            "historyMessages", "priorVersion", "savedVersion", "startedAt",
            "memoryId", "summaryId", "dimensions", "sourceSession", "retryCount", "rank", "replacedId", "sourceTurn",
            "minScore", "topScore", "score");
    private static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>("""
            local v=redis.call('incr',KEYS[1])
            if v==1 then redis.call('pexpire',KEYS[1],ARGV[1]) end
            return v
            """, Long.class);
    private final DiagnosticQueryRepository repository;
    private final DiagnosticSettings settings;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final StringRedisTemplate redis;
    private final Semaphore permits;
    private final com.ai.service.ModelMessageStore messages;
    private final com.ai.config.AiCsProperties config;
    private final com.ai.service.DistillationDiagnostics background;
    private static final String CLOSED = "CLOSED";

    public DiagnosticQueryServiceImpl(DiagnosticQueryRepository repository, DiagnosticSettings settings,
            ObjectMapper json, MeterRegistry metrics, StringRedisTemplate redis,
            com.ai.service.ModelMessageStore messages, com.ai.config.AiCsProperties config,
            com.ai.service.DistillationDiagnostics background) {
        this.background = background;
        this.messages = messages;
        this.config = config;
        this.repository = repository;
        this.settings = settings;
        this.json = json;
        this.metrics = metrics;
        this.redis = redis;
        permits = new Semaphore(settings.getReaders());
    }

    @Override
    public boolean available() {
        // 兼容旧前端的能力探测。面板是普通内部通道的系统功能，和个人调试授权无关。
        Long tenant = TenantContext.currentTenantId();
        return tenant != null && !config.getEvaluation().reserved(tenant);
    }

    /** 不记录查询串，授权依赖异常、无法检查配额时一律拒绝。 */
    private <T> T read(String operation, long target, Function<TenantContext.Identity, T> query) {
        TenantContext.Identity caller = TenantContext.current();
        if (caller == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        long start = System.nanoTime();
        boolean allowed = false;
        try {
            if (!available()) {
                throw new BizException(ErrorCode.FORBIDDEN);
            }
            String key = RedisKeys.PREFIX + "diagnostic:read:" + caller.getTenantId();
            if (redis.execute(LIMIT, List.of(key + KEY_SEPARATOR + caller.getUserId()), BURST_WINDOW) > USER_BURST
                    || redis.execute(LIMIT, List.of(key), "1000") > 10 || !permits.tryAcquire()) {
                throw new BizException(ErrorCode.RATE_LIMITED);
            }
            try {
                T result = query.apply(caller);
                allowed = true;
                return result;
            } finally {
                permits.release();
            }
        } catch (BizException business) {
            throw business;
        } catch (RuntimeException failure) {
            log.warn("诊断查询依赖异常 type={}", failure.getClass().getSimpleName());
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        } finally {
            log.info("诊断审计 tenant={} account={} operation={} target={} allowed={}",
                    caller.getTenantId(), caller.getUserId(), operation, target, allowed);
            metrics.timer("aics.diagnostic.query", "operation", operation, "result", allowed ? "ok" : "denied")
                    .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    /** 两个目标使用同一次鉴权与配额，拒绝时也审计对照目标。 */
    @Override
    public <T> T versionRead(long turn, Long against, boolean content,
            Function<TenantContext.Identity, T> query) {
        try {
            return read(content ? "componentContent" : against == null ? "versions" : "versionDiff", turn, query);
        } finally {
            if (against != null) {
                log.info("版本对照审计 target={} against={}", turn, against);
            }
        }
    }

    private void validate(int page, int size) {
        if (page < 1 || page > MAX_PAGE || size < 1 || size > MAX_SIZE) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
    }

    @Override
    public List<DiagnosticView> sessions(Long sessionId, Long turnId, String status, String q,
                                          int days, int page, int size) {
        return read("sessions", 0, caller -> {
            validate(page, size);
            boolean invalidQuery = q != null && (q.strip().length() < 2 || q.length() > 64 || !SafeSummary.of(q).equals(q));
            boolean invalidStatus = status != null && !STATES.contains(status);
            if (days < 1 || days > MAX_DAYS || invalidStatus || invalidQuery) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT);
            }
            return repository.sessions(caller, sessionId, turnId, status, q, days, page, size)
                    .stream().map(this::project).toList();
        });
    }

    @Override
    public List<DiagnosticView> turns(long sessionId, int page, int size) {
        return read("turns", sessionId, caller -> {
            validate(page, size);
            return repository.turns(caller, sessionId, page, size).stream().map(this::project).toList();
        });
    }

    @Override
    public JsonNode messages(long turnId, int seq) {
        return read("model", turnId, caller -> {
            DiagnosticView view = repository.detail(caller, turnId);
            if (view == null || !caller.getUserId().equals(view.getOwnerId())) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            return messages.load(caller, turnId, seq, view);
        });
    }

    @Override
    public JsonNode distillationMessages(long turnId, int seq) {
        return read("distill-model", turnId, caller -> {
            var view = repository.detail(caller, turnId);
            if (view == null || !caller.getUserId().equals(view.getOwnerId()) || !CLOSED.equals(view.getSessionState())) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            String session = view.getSessionId();
            return messages.load(caller, "session:" + session, seq, background.read(caller, session));
        });
    }

    @Override
    public DiagnosticView detail(long turnId) {
        return read("detail", turnId, caller -> {
            DiagnosticView view = repository.detail(caller, turnId);
            if (view == null) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            view.setDistillationEnabled(Boolean.TRUE.equals(config.getDistillation().getEnabled()));
            // 普通管理查询可以跨用户。模型调试只针对自己的已授权轮次，不能借用目标身份。
            var owner = new TenantContext.Identity(caller.getTenantId(), view.getOwnerId());
            view.setModelDebug(caller.equals(owner) && settings.modelAllowed(caller.getTenantId(), caller.getUserId())
                    && repository.debugGranted(caller));
            view.setMemoryEnabled(Boolean.TRUE.equals(config.getMemory().getEnabled()));
            view.setDistillationIncluded(config.getDistillation().includes(Long.parseLong(view.getSessionId()),
                    owner.getTenantId(), owner.getUserId()));
            if (CLOSED.equals(view.getSessionState())) {
                loadBackground(view, owner);
            }
            return project(view);
        });
    }

    /** 后台执行和轮次各自有独立的时钟及保留期。 */
    private void loadBackground(DiagnosticView view, TenantContext.Identity owner) {
        try {
            String snapshot = background.read(owner, view.getSessionId());
            if (snapshot != null) {
                var data = safe(json.readTree(snapshot), 0);
                com.ai.diagnostic.DiagnosticNodes.describe(view, data);
                view.setDistillation(data);
            }
        } catch (Exception failure) {
            log.warn("会话级诊断不可用 cause={}", failure.getClass().getSimpleName());
        }
    }

    /** 旧版只读可证字段，不从业务原文反填。 */
    private DiagnosticView project(DiagnosticView view) {
        // 早期渠道曾直接用外部标识作为用户号；只展示短数字平台编号。
        String owner = view.getOwnerId();
        view.setOwnerLabel(owner != null && owner.matches("[0-9]{1,6}") ? "用户 #" + owner : "用户标识已隐藏");
        boolean expired = "EXPIRED".equals(view.getAvailability());
        view.setQuestion(expired ? "" : SafeSummary.of(view.getQuestion()));
        view.setAnswer(expired || INTERRUPTED.equals(view.getStatus()) ? "" : SafeSummary.of(view.getAnswer()));
        if (view.getStored() != null && !expired) {
            try {
                JsonNode data = json.readTree(view.getStored());
                if (!data.isObject()) {
                    view.setAvailability(PARTIAL);
                    return view;
                }
                // 旧版日志没有可靠的时间轴或自由文本约束，不能按新版递归透传。
                if (Integer.valueOf(1).equals(view.getVersion())) {
                    view.setDetail(LegacyDiagnostic.project(data));
                    return view;
                }
                view.setDetail(safe(data, 0));
                com.ai.diagnostic.DiagnosticNodes.describe(view);
                if (PARTIAL.equals(data.path(COMPLETENESS).asText())) {
                    view.setAvailability(PARTIAL);
                }
            } catch (Exception malformed) {
                view.setAvailability(PARTIAL);
            } finally {
                view.setStored(null);
            }
        }
        return view;
    }

    /** 深度、数组长度和字段白名单三重约束，未知报文与历史异常原文不得直接下发。 */
    private JsonNode safe(JsonNode node, int depth) {
        if (depth > MAX_DEPTH) {
            return json.nullNode();
        }
        if (node.isObject()) {
            ObjectNode target = json.createObjectNode();
            node.fields().forEachRemaining(field -> {
                if (REQUEST_TRACE.equals(field.getKey())) {
                    if (field.getValue().isTextual() && field.getValue().textValue().matches(TRACE_PATTERN)) {
                        target.put(field.getKey(), field.getValue().textValue());
                    }
                } else if (BRANCH_ID.equals(field.getKey())) {
                    target.put(BRANCH_ID, SafeSummary.branch(field.getValue().textValue()));
                } else if (DOCUMENT_ID.equals(field.getKey()) || CHUNK_ID.equals(field.getKey())) {
                    target.put(field.getKey(), SafeSummary.identifier(field.getValue().asText(null)));
                } else if (KEYS.contains(field.getKey())) {
                    target.set(field.getKey(), safe(field.getValue(), depth + 1));
                }
            });
            return target;
        }
        if (node.isArray()) {
            var array = json.createArrayNode();
            for (int i = 0; i < Math.min(MAX_ITEMS, node.size()); i++) {
                array.add(safe(node.get(i), depth + 1));
            }
            return array;
        }
        return node.isTextual() ? json.getNodeFactory().textNode(SafeSummary.of(node.textValue())) : node;
    }

    /** 对照侧也要审计，不能把快照编号和原有轮次编号混记。 */
    @Override
    public <T> T catalogRead(long id, Long against, boolean content, Function<TenantContext.Identity, T> query) {
        try {
            return read(content ? "snapshotContent" : "versionCatalog", id, query);
        } finally {
            if (against != null) {
                log.info("快照对照审计 snapshot={} against={}", id, against);
            }
        }
    }

    /** 评测汇总审计不记录外部批次和试次明细。 */
    @Override
    public <T> T evaluationRead(long id, Long against, Function<TenantContext.Identity, T> query) {
        try {
            return read("versionEvaluation", id, query);
        } finally {
            if (against != null) {
                log.info("配套评测对照 snapshot={} against={}", id, against);
            }
        }
    }
}
