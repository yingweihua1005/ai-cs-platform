package com.ai.service;

import com.ai.agent.HarnessAgentRuntime;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.EvaluationWire;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.config.DiagnosticSettings;
import com.ai.config.McpClientRegistry;
import com.ai.entity.EvalTrial;
import com.ai.guard.GuardWordMatcher;
import com.ai.repository.EvalTrialRepository;
import com.ai.repository.TurnRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 专用部署的评测授权、清单生成与只读试次核账。所有业务状态由共享库提供。
 * @author ai-cs-platform
 */
@Service
@lombok.extern.slf4j.Slf4j
@RequiredArgsConstructor
public class EvaluationService {
    private static final String EVALUATION_PREFIX = "/api/evaluation/";
    private static final String TURN_PATH = "/api/turns";
    private static final String GET_METHOD = "GET";
    private static final String POST_METHOD = "POST";
    private static final String TURN_READ = "/api/turns/[0-9]{1,19}(/events)?";
    private static final String DIGEST_PATTERN = "[0-9a-f]{64}";
    private static final String TASKS_PATH = "/routeV2/tasks";
    private static final String BLOCK = "BLOCK";
    private static final String REVISION_PATTERN = "[0-9a-f]{40}";
    private static final String CHANNEL_PATTERN = "[!-~]{32,256}";
    /** 与 TurnTrace 的回答分类一致，ASK 从真实动作单独读取。 */
    private static final Map<String, String> ANSWER_TYPES = Map.of(
            "PARTIAL_FAILURE", "PARTIAL_ANSWER", "UNVERIFIED_RESULT", "UNVERIFIED",
            "DIRECT", "NORMAL", "CHAT", "NORMAL", "ACCEPTED", "NORMAL");
    private static final String READY = "READY";

    private static final int MANIFEST_LIMIT = 65536;
    private static final int RECEIPT_LIMIT = 131072;
    private static final String CALLS = "calls";
    private final AiCsProperties properties;
    private final DiagnosticSettings diagnostics;
    private final McpClientRegistry tools;
    private final HarnessAgentRuntime runtime;
    private final GuardWordLibraryService words;
    private final EvalTrialRepository trials;
    private final TurnRepository turns;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /** 启用时禁止复用普通部署的记忆与渠道，拒绝缺失身份和密钥的配置。 */
    @jakarta.annotation.PostConstruct
    public void validate() {
        var c = properties.getEvaluation();
        if (!c.isEnabled()) {
            return;
        }
        for (String binding : new String[]{c.getProjectKey(), c.getPrincipalRef(), c.getTargetKey(),
                c.getKeyId(), c.getEnvironment()}) {
            if (binding == null || !binding.matches("[a-zA-Z0-9._-]{1,64}")) {
                throw new IllegalStateException("评测部署标识缺失或不合法");
            }
        }
        if (c.getTenantId() < 1 || c.getAccountId() < 1 || c.getGrantVersion() < 1
                || c.getBuild() == null || !c.getBuild().matches(DIGEST_PATTERN)) {
            throw new IllegalStateException("评测账号、授权代次或构建摘要无效");
        }
        if (c.getRevision() == null || !c.getRevision().matches(REVISION_PATTERN)) {
            throw new IllegalStateException("缺少真实构建提交号");
        }
        if (c.getChannel() == null || !c.getChannel().matches(CHANNEL_PATTERN)
                || c.getChannel().equals(c.getSigningKey()) || c.getSigningKey() == null) {
            throw new IllegalStateException("评测通道与签名配置不合法");
        }
        if (!Boolean.FALSE.equals(properties.getMemory().getEnabled())
                || !Boolean.FALSE.equals(properties.getDistillation().getEnabled())
                || !Boolean.FALSE.equals(properties.getWecom().getEnabled())
                || !Boolean.TRUE.equals(properties.getGuard().getEnabled())) {
            throw new IllegalStateException("请禁用记忆、蒸馏、企微并启用守卫");
        }
        if (!diagnostics.isEnabled() || !diagnostics.isCapture() || diagnostics.isReadable()) {
            throw new IllegalStateException("离线评测部署配置或隔离条件不完整");
        }
        EvaluationWire.sign("manifest", c.getKeyId(), "", c.getSigningKey());
        verifyArtifact(c.getBuild());
    }

    /** 专用部署必须运行完整可追溯的 Spring Boot 包，拒绝散装 class 或自报不符的摘要。 */
    private void verifyArtifact(String expected) {
        var jar = new org.springframework.boot.system.ApplicationHome(EvaluationService.class).getSource();
        if (jar == null || !jar.isFile()) {
            throw new IllegalStateException("评测部署必须从已归档的可执行包启动");
        }
        try (var file = java.nio.file.Files.newInputStream(jar.toPath())) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            new java.security.DigestInputStream(file, digest).transferTo(java.io.OutputStream.nullOutputStream());
            if (!expected.equals(java.util.HexFormat.of().formatHex(digest.digest()))) {
                throw new IllegalStateException("运行包与登记的构建摘要不符");
            }
        } catch (java.io.IOException | java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("无法核验评测制品", failure);
        }
    }

    /** 每次访问和执行前重验专用授权。 */
    public void authorize() {
        var c = properties.getEvaluation();
        var identity = TenantContext.current();
        if (!c.isEnabled() || identity == null || c.getTenantId() != identity.getTenantId()
                || !Long.toString(c.getAccountId()).equals(identity.getUserId()) || !trials.active(c)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
    }

    /** 专用账号只允许受控读取和分离式提交。正常部署拒绝保留协议。 */
    public void checkAccess(String method, String path, String protocol, String channel) {
        var c = properties.getEvaluation();
        if (!c.isEnabled()) {
            if (protocol != null || channel != null || path.startsWith(EVALUATION_PREFIX)) {
                throw new BizException(ErrorCode.FORBIDDEN);
            }
            return;
        }
        authorize();
        if (!EvaluationWire.PROTOCOL.equals(protocol) || !EvaluationWire.matches(c.getChannel(), channel)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        if (POST_METHOD.equals(method) && TURN_PATH.equals(path)) {
            return;
        }
        if (GET_METHOD.equals(method)) {
            if (path.startsWith(EVALUATION_PREFIX)) {
                return;
            }
            if (path.matches(TURN_READ)) {
                try {
                    require(null, Long.valueOf(path.split("/")[3]));
                } catch (NumberFormatException invalid) {
                    throw new BizException(ErrorCode.INVALID_ARGUMENT);
                }
                return;
            }
        }
        throw new BizException(ErrorCode.FORBIDDEN);
    }

    /** 配置和回执采用同一紧凑序列化策略，超出协议限制拒绝签发。 */
    private String encode(Object data) {
        try {
            return json.writeValueAsString(data);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new BizException(ErrorCode.INTERNAL_ERROR);
        }
    }

    /** 摘要仅包含调用参数和模板依据，排除密钥。 */
    private String model(AiCsProperties.Endpoint model) {
        return EvaluationWire.digest(encode(java.util.Arrays.asList(model.getBaseUrl(), model.getModelId(),
                model.getMaxCompletionTokens(), model.getReasoningEffort(), model.getMaxRetries(), model.getTimeoutMs())));
    }

    /** 捕获真实装配、发现的工具和受理时实际使用的词库快照。 */
    private String snapshot(GuardWordMatcher matcher) {
        var c = properties.getEvaluation();
        var k = properties.getKnowledge();
        var defs = new TreeMap<String, Object>();
        tools.all().forEach((source, value) -> defs.put(source, value.definitions()));
        var m = new TreeMap<String, Object>();
        m.put("protocol", EvaluationWire.PROTOCOL);
        m.put("projectKey", c.getProjectKey());
        m.put("principalRef", c.getPrincipalRef());
        m.put("targetKey", c.getTargetKey());
        m.put("environment", c.getEnvironment());
        m.put("grantVersion", c.getGrantVersion());
        m.put("workspacePolicy", "TRIAL");
        m.put("build", c.getBuild());
        m.put("revision", c.getRevision());
        m.put("memoryPolicy", "OFF");
        m.put("toolPolicy", "READ_ONLY");
        m.put("knowledgeVersion", "UNPINNED");
        m.put("retrievalDigest", EvaluationWire.digest(encode(java.util.Arrays.asList(k.getEnabled(),
                k.getBaseUrl(), k.getTopK(), k.getBudget()))));
        m.put("routeDigest", EvaluationWire.digest(encode(properties.getAgent())));
        m.put("toolsDigest", EvaluationWire.digest(encode(defs)));
        m.put("guardDigest", EvaluationWire.digest(encode(List.of(properties.getGuard(), matcher.version(),
                matcher.entries().stream().map(this::encode).sorted().toList()))));
        var models = Map.of("primary", model(properties.getModel().getPrimary()),
                "small", model(properties.getModel().getSmall()));
        m.put("components", Map.of("models", models, "guardVersion", matcher.version()));
        m.put("modelsDigest", EvaluationWire.digest(encode(models)));
        m.put("promptsDigest", runtime.getPromptDigest());
        m.put("limits", Map.of("maxQuestionChars", 8000, "maxEvidenceBytes", RECEIPT_LIMIT,
                "maxConcurrentTrials", properties.getCapacity().getTenantMaxConcurrentTurns()));
        m.put("capabilities", List.of("GUARD_DECISION", "ROUTE_ACTION", "SIGNED_RESULT", "SINGLE_TURN", "TRIAL_LOOKUP", "USAGE"));
        return encode(m);
    }

    /** 跨线程回调每次复核账号、授权代次与试次归属，恢复原有线程上下文。 */
    public void recheck(long turn) {
        var c = properties.getEvaluation();
        if (!c.isEnabled()) {
            return;
        }
        var previous = TenantContext.current();
        try {
            TenantContext.set(c.getTenantId(), Long.toString(c.getAccountId()));
            authorize();
            require(null, turn);
        } finally {
            if (previous == null) {
                TenantContext.clear();
            } else {
                TenantContext.set(previous.getTenantId(), previous.getUserId());
            }
        }
    }

    /** 授权过期后仍需执行内容清理，幂等条件允许多实例扫描。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void purge() {
        var c = properties.getEvaluation();
        if (c.isEnabled()) {
            try {
                TenantContext.set(c.getTenantId(), Long.toString(c.getAccountId()));
                trials.purge(c.getTenantId());
            } finally {
                TenantContext.clear();
            }
        }
    }

    /** 每批只做本地签发。事务回滚或进程退出后行锁自动释放，其他实例可重新领取。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
    public void sealPending() {
        var c = properties.getEvaluation();
        if (!c.isEnabled()) {
            return;
        }
        try {
            TenantContext.set(c.getTenantId(), Long.toString(c.getAccountId()));
            tx.executeWithoutResult(status -> {
                for (EvalTrial row : trials.pending(c)) {
                    String proof = null;
                    try {
                        String raw = new String(row.getReceiptRaw(), StandardCharsets.UTF_8);
                        proof = EvaluationWire.sign("receipt", row.getKeyId(), raw, c.getSigningKey());
                    } catch (RuntimeException failure) {
                        log.error("评测回执签发失败 turnId={} attempt={} cause={}", row.getTurnId(),
                                row.getSealAttempts() + 1, failure.getClass().getSimpleName());
                    }
                    trials.seal(row, proof);
                }
            });
        } finally {
            TenantContext.clear();
        }
    }

    /** 返回不可重排的签名原文。 */
    public Map<String, String> manifest() {
        authorize();
        var c = properties.getEvaluation();
        String raw = snapshot(words.current());
        if (raw.getBytes(StandardCharsets.UTF_8).length > MANIFEST_LIMIT) {
            throw new BizException(ErrorCode.INTERNAL_ERROR);
        }
        return Map.of("snapshot", raw, "keyId", c.getKeyId(), "protocol", EvaluationWire.PROTOCOL,
                "proof", EvaluationWire.sign("manifest", c.getKeyId(), raw, c.getSigningKey()));
    }

    /** 双向核对绑定，拒绝越权和过期访问。 */
    private EvalTrial require(String trial, Long turn) {
        var row = trials.find(properties.getEvaluation(), trial, turn);
        if (row == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        if (!row.getExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new BizException(ErrorCode.EVAL_EXPIRED);
        }
        return row;
    }

    /** 单个受理事务的局部状态。提交和回滚动作互斥，不进入跨请求缓存。 */
    @lombok.Getter
    @lombok.RequiredArgsConstructor
    public static final class Admission {
        private final GuardWordMatcher matcher;
        private final String snapshot;
        private Runnable dispatch;
        private volatile Thread watchdog;

        /** 监视线程仅随在途请求存在，不承载全局配额。 */
        public void watch(Runnable action) {
            watchdog = Thread.startVirtualThread(action);
        }

        /** 执行结束或线程池拒绝后停止续约。 */
        public void stop() {
            if (watchdog != null) {
                watchdog.interrupt();
            }
        }
        private Runnable release;

        /** 执行池在数据库事务提交之后才能收到任务。 */
        public void defer(Runnable work, Runnable rollback) {
            dispatch = work;
            release = rollback;
        }
    }

    /** 复用已提交绑定时重新核对所有不可变输入。 */
    private Map<String, Object> accepted(EvalTrial row, String run, String input, String digest, boolean replay) {
        if (!row.getRunId().equals(run) || !row.getQuestionDigest().equals(input)
                || !row.getManifestDigest().equals(digest)) {
            throw new BizException(ErrorCode.EVAL_CONFLICT);
        }
        if (!row.getExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new BizException(ErrorCode.EVAL_EXPIRED);
        }
        return Map.of("turnId", row.getTurnId().toString(), "sessionId", row.getSessionId().toString(),
                "status", turns.getById(row.getTurnId()).getStatus(), "replayed", replay);
    }

    /** 先占位再创建会话。唯一冲突在事务外读获胜者，未知提交结果保留 UNKNOWN。 */
    public Map<String, Object> submit(com.ai.dto.TurnSubmitRequest request, String run, String trial,
            String digest, java.util.function.Consumer<String> acceptance, com.ai.service.TurnService service) {
        authorize();
        var c = properties.getEvaluation();
        String uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
        if (!run.matches(uuid) || !trial.matches(uuid) || !digest.matches(DIGEST_PATTERN)
                || request.getSessionId() != null || request.getReplyToTurnId() != null
                || !("aqp1-" + trial).equals(request.getIdempotencyKey()) || request.getMessage().length() > 8000) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
        String input = EvaluationWire.digest(request.getMessage());
        var prior = trials.find(c, trial, null);
        if (prior != null) {
            var result = accepted(prior, run, input, digest, true);
            acceptance.accept("ACCEPTED");
            return result;
        }
        var matcher = words.current();
        var context = new Admission(matcher, snapshot(matcher));
        if (!digest.equals(EvaluationWire.digest(context.snapshot))) {
            acceptance.accept("NOT_ACCEPTED");
            throw new BizException(ErrorCode.EVAL_DRIFT);
        }
        EvalTrial row = new EvalTrial();
        row.setProjectKey(c.getProjectKey());
        row.setPrincipalRef(c.getPrincipalRef());
        row.setTargetKey(c.getTargetKey());
        row.setTenantId(c.getTenantId());
        row.setUserId(Long.toString(c.getAccountId()));
        row.setGrantVersion(c.getGrantVersion());
        row.setTrialId(trial);
        row.setRunId(run);
        row.setManifestDigest(digest);
        row.setQuestionDigest(input);
        row.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusDays(14));
        try {
            tx.executeWithoutResult(status -> {
                trials.save(row);
                var response = service.submitEvaluation(request, context);
                var turn = turns.getById(response.getTurnId());
                row.setSessionId(turn.getSessionId());
                row.setTurnId(turn.getId());
                row.setExecutionId(turn.getExecutionId());
                if (context.dispatch == null || turn.getExecutionId() == null || !trials.updateById(row)) {
                    throw new BizException(ErrorCode.EVAL_CONFLICT);
                }
            });
        } catch (RuntimeException failure) {
            if (context.release != null) {
                context.release.run();
            }
            if (failure instanceof org.springframework.dao.DuplicateKeyException) {
                var result = accepted(require(trial, null), run, input, digest, true);
                acceptance.accept("ACCEPTED");
                return result;
            }
            if (failure instanceof BizException && row.getId() != null) {
                acceptance.accept("NOT_ACCEPTED");
            }
            throw failure;
        }
        acceptance.accept("ACCEPTED");
        context.dispatch.run();
        return accepted(row, run, input, digest, false);
    }

    /** 将真实终态和最低限度的可验证事实放在同一事务，CAS 未胜出绝不覆盖。 */
    public boolean finish(Admission admission, long turn, java.util.function.BooleanSupplier commit,
            String answer, String input, String output, com.ai.agent.intent.v2.RouteRun route) {
        if (admission == null) {
            return commit.getAsBoolean();
        }
        authorize();
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!commit.getAsBoolean()) {
                return false;
            }
            var row = require(null, turn);
            var c = properties.getEvaluation();
            var result = turns.getById(turn);
            var data = new TreeMap<String, Object>(lookup(row.getTrialId()));
            data.remove("acceptance");
            data.remove("evidenceState");
            data.put("protocol", EvaluationWire.PROTOCOL);
            data.put("projectKey", row.getProjectKey());
            data.put("principalRef", row.getPrincipalRef());
            data.put("grantVersion", row.getGrantVersion());
            data.put("targetKey", row.getTargetKey());
            data.put("environment", c.getEnvironment());
            data.put("build", c.getBuild());
            data.put("questionDigest", row.getQuestionDigest());
            data.put("answerDigest", EvaluationWire.digest(answer));
            data.put("guard", Map.of("input", input, "output", output));
            data.put("admissionDigest", row.getManifestDigest());
            data.put("versionState", admission.snapshot.equals(snapshot(admission.matcher)) ? "MATCH" : "CONFIG_DRIFT");
            data.put("executionVersions", Map.of("guardVersion", admission.matcher.version(),
                    "mainPrompt", runtime.getPromptDigest()));
            var actions = new java.util.ArrayList<String>();
            if (route != null) {
                var node = json.createObjectNode();
                route.diagnostics(node, false);
                for (var task : node.at(TASKS_PATH)) {
                    if ("OK".equals(task.path("status").asText())) {
                        actions.add(task.path("action").asText());
                    }
                }
            }
            data.put("routeActions", actions);
            data.put("answerType", classify(input, output, route));
            data.put("status", result.getStatus());
            data.put("diagnosticState", "PARTIAL");
            var meter = com.ai.diagnostic.TurnTrace.current().trace().getEvaluationUsage();
            var measured = meter.snapshot();
            // 正常进入模型链却没有传输记录时，保留未知分母，不将缺报记为零次。
            if (route != null && Integer.valueOf(0).equals(measured.get(CALLS))) {
                data.put("missing", List.of("CALLS", "RETRIEVAL", "ROUTING", "TIMING", "USAGE"));
            } else {
                data.put("usage", measured);
                data.put("missing", List.of("CALLS", "RETRIEVAL", "ROUTING", "TIMING"));
            }
            data.put("sealedAt", java.time.Instant.now().toString());
            data.put("expiresAt", row.getExpiresAt().toInstant(ZoneOffset.UTC).toString());
            String raw = encode(data);
            row.setReceiptRaw(raw.getBytes(StandardCharsets.UTF_8));
            row.setNextSealAt(LocalDateTime.now(ZoneOffset.UTC));
            row.setKeyId(c.getKeyId());
            if (row.getReceiptRaw().length > RECEIPT_LIMIT || !trials.updateById(row)) {
                throw new BizException(ErrorCode.INTERNAL_ERROR);
            }
            return true;
        }));
    }

    /** 守卫拦截优先，路由追问动作另行核验。 */
    private String classify(String input, String output, com.ai.agent.intent.v2.RouteRun route) {
        if (BLOCK.equals(input) || BLOCK.equals(output)) {
            return "BLOCKED";
        }
        if (route == null || route.reason() == null) {
            return "UNKNOWN";
        }
        return ANSWER_TYPES.getOrDefault(route.reason(), "CLARIFY");
    }

    /** 试次查询只定位已提交执行，不能触发问答。 */
    public Map<String, String> lookup(String trial) {
        authorize();
        var row = require(trial, null);
        var turn = turns.getById(row.getTurnId());
        return Map.of("runId", row.getRunId(), "trialId", row.getTrialId(), "turnId", row.getTurnId().toString(),
                "sessionId", row.getSessionId().toString(), "executionId", row.getExecutionId(),
                "manifestDigest", row.getManifestDigest(), "acceptance", "ACCEPTED", "status", turn.getStatus(),
                "evidenceState", state(row, turn.getStatus()));
    }

    /** 已终结但缺少原件不能无限等待。 */
    private String state(EvalTrial row, String status) {
        if (row.getReceiptRaw() != null && row.getProof() != null) {
            return READY;
        }
        if (row.getNextSealAt() != null && properties.getEvaluation().getKeyId().equals(row.getKeyId())) {
            return "PENDING";
        }
        return "RUNNING".equals(status) || "PENDING".equals(status) ? "PENDING" : "UNAVAILABLE";
    }

    /** 读原始签名材料，不从当前配置重建。 */
    public Map<String, String> evidence(String trial, long turn) {
        authorize();
        var row = require(trial, turn);
        String state = state(row, turns.getById(turn).getStatus());
        if (!READY.equals(state)) {
            return Map.of("state", state, "reason", "TERMINAL_FACTS_MISSING");
        }
        return Map.of("state", state, "protocol", EvaluationWire.PROTOCOL, "keyId", row.getKeyId(),
                "receipt", new String(row.getReceiptRaw(), StandardCharsets.UTF_8), "proof", row.getProof());
    }
}
