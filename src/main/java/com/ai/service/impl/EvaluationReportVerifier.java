package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.EvaluationWire;
import com.ai.config.AiCsProperties.Evaluation;
import com.ai.dto.VersionEvaluation.Report;
import com.ai.dto.VersionEvaluation.Score;
import com.ai.entity.EvalTrial;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单次查询内逐项对账工作台首判和客服签名原件。实例不跨线程，全部匹配才允许输出汇总。
 * 不重判、不返回题面或原件。批次核验失败统一拒绝，不暴露哪一条试次属于其他范围。
 * @author ai-cs-platform
 */
final class EvaluationReportVerifier {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ANSWER = "answer";
    private static final String DONE = "DONE";
    private static final String BUILD = "build";
    private static final String STATUS = "status";
    private static final String EXECUTION = "executionId";
    private static final String SUCCESS = "SUCCEEDED";
    private static final Set<String> STAGES = Set.of("MAIN", "DOMAIN", "COMPACTION", "GUARD");
    private final Evaluation scope;
    private final String run;
    private final String digest;
    private final JsonNode plan;
    private final Map<String, JsonNode> remaining = new HashMap<>();
    private final String criteria;
    private final String policy;
    /** 仅 v3 允许核对未掩码的原答，v2 的题面曾在派发前做掩码处理。 */
    private static final String ORIGINAL = "aics-criteria-v3/aics-metrics-v1";
    private static final String MASKED = "aics-criteria-v2/aics-metrics-v1";
    private static final Set<String> POLICIES = Set.of(ORIGINAL, MASKED, "aics-criteria-v1/aics-metrics-v1");
    private Instant expires = Instant.MAX;
    private int passed;
    private int failed;
    private int unknown;
    private int errors;

    /**
     * @param scope 当前授权目标及验签配置
     * @param run 已获授权的批次
     * @param detail 工作台 RunDetail，只有请求内可使用
     * @param count 配套绑定数，必须与完整批次一一对应
     */
    EvaluationReportVerifier(Evaluation scope, String run, JsonNode detail, long count) {
        this.scope = scope;
        this.run = run;
        var info = detail.path("run");
        var config = info.path("plan");
        var environment = config.path("environment");
        String raw = text(environment, "agent");
        check(run.equals(text(info, "id")) && DONE.equals(text(info, STATUS)));
        signature("manifest", raw, text(environment, "keyId"), text(environment, "proof"));
        digest = EvaluationWire.digest(raw);
        plan = parse(raw);
        identity(plan);
        check(text(config, BUILD).equals(text(plan, BUILD)));
        var trials = detail.path("trials");
        check(trials.isArray() && count > 0 && trials.size() == count);
        // 对实际执行的每份用例分别摘要。排序消除派发顺序差异，重复次数仍保留。
        List<String> cases = new ArrayList<>();
        for (var trial : trials) {
            check(remaining.put(text(trial, "id"), trial) == null && trial.path("item").path("spec").isObject());
            cases.add(EvaluationWire.digest(RuntimeManifest.encode(trial.path("item"))));
        }
        cases.sort(null);
        var request = config.path("request");
        policy = text(environment, "policy");
        check(POLICIES.contains(policy));
        check(environment.path("judge").isTextual());
        criteria = EvaluationWire.digest(RuntimeManifest.encode(List.of(cases, text(config, "grader"),
                policy, environment.path("judge"), request.path("purpose"),
                request.path("scoringProfileId"))));
    }

    /** @param condition 任一字段缺失、过期或不一致时拒绝整个报告。 */
    private static void check(boolean condition) {
        if (!condition) {
            throw new BizException(ErrorCode.EVAL_CONFLICT);
        }
    }

    /** @return 协议必填字符串，不做隐式类型转换。 */
    private static String text(JsonNode node, String key) {
        String value = node.path(key).textValue();
        check(value != null && !value.isBlank());
        return value;
    }

    /** @return 保持签名覆盖的字节不变，解析失败不输出原文。 */
    private static JsonNode parse(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (IOException invalid) {
            throw new BizException(ErrorCode.EVAL_CONFLICT);
        }
    }

    /** 只接受当前有效密钥签发的原始字节，历史失效密钥不能由报告指定。 */
    private void signature(String kind, String raw, String key, String proof) {
        check(scope.getKeyId().equals(key)
                && EvaluationWire.matches(EvaluationWire.sign(kind, key, raw, scope.getSigningKey()), proof));
    }

    /** 原始清单与每份回执分别对照当前授权，不使用工作台自报身份切换目标。 */
    private void identity(JsonNode node) {
        check(EvaluationWire.PROTOCOL.equals(text(node, "protocol"))
                && scope.getProjectKey().equals(text(node, "projectKey"))
                && scope.getPrincipalRef().equals(text(node, "principalRef"))
                && scope.getTargetKey().equals(text(node, "targetKey"))
                && scope.getEnvironment().equals(text(node, "environment"))
                && node.path("grantVersion").isIntegralNumber()
                && scope.getGrantVersion() == node.path("grantVersion").longValue());
    }

    /** @param row 当前配套版本的一条真实绑定，重复或缺失试次均无法通过。 */
    void accept(EvalTrial row) {
        var trial = remaining.remove(row.getTrialId());
        check(trial != null && DONE.equals(text(trial, STATUS)) && SUCCESS.equals(row.getTerminalStatus())
                && run.equals(row.getRunId()) && digest.equals(row.getManifestDigest())
                && text(plan, BUILD).equals(row.getAdmittedBuild()) && row.getReceiptRaw() != null);
        String raw = new String(row.getReceiptRaw(), StandardCharsets.UTF_8);
        signature("receipt", raw, row.getKeyId(), row.getProof());
        var facts = parse(raw);
        identity(facts);
        check(run.equals(text(facts, "runId")) && row.getTrialId().equals(text(facts, "trialId"))
                && row.getQuestionDigest().equals(text(facts, "questionDigest"))
                && digest.equals(text(facts, "manifestDigest")) && digest.equals(text(facts, "admissionDigest"))
                && SUCCESS.equals(text(facts, STATUS)) && row.getAdmittedBuild().equals(text(facts, BUILD)));
        check(row.getExecutionId().equals(text(facts, EXECUTION)));
        references(row, facts);
        versions(facts);
        Instant until = Instant.parse(text(facts, "expiresAt"));
        if (until.isBefore(expires)) {
            expires = until;
        }
        var result = trial.path("result");
        var trace = result.path("trace");
        check("AICS".equals(text(trace, "source")) && trace.path("replayed").isBoolean()
                && !trace.path("replayed").booleanValue());
        references(row, trace);
        check(row.getExecutionId().equals(text(trace.path("usage"), EXECUTION)));
        // 按工作台冻结策略核题答。历史脱敏投影不能替代原答，旧题以已签发的实际输入摘要为准。
        if (!MASKED.equals(policy)) {
            check(row.getQuestionDigest().equals(EvaluationWire.digest(text(trial.at("/item/spec"), "question"))));
        }
        // 工作台 ExecutionJournal 在受限协议下只保留引用，批次接口的 answer 可为空。
        // 空投影只核签名及执行引用，绝不额外请求含原答的试次接口。
        String answer = text(facts, "answerDigest");
        check(answer.matches("[a-f0-9]{64}"));
        if (ORIGINAL.equals(policy) && result.hasNonNull(ANSWER)) {
            check(result.path(ANSWER).isTextual()
                    && answer.equals(EvaluationWire.digest(result.get(ANSWER).textValue())));
        }
        switch (text(result, "verdict")) {
            case "PASS":
                passed++;
                break;
            case "FAIL":
                failed++;
                break;
            case "UNKNOWN":
                unknown++;
                break;
            case "ERROR":
                errors++;
                break;
            default:
                throw new BizException(ErrorCode.EVAL_CONFLICT);
        }
    }

    /** 客服回执与工作台投影必须都指向这次执行。 */
    private static void references(EvalTrial row, JsonNode ref) {
        check(row.getSessionId().toString().equals(text(ref, "sessionId"))
                && row.getTurnId().toString().equals(text(ref, "turnId")));
    }

    /** 按 R5 的真实阶段核对模型。零调用守卫拦截允许空阶段，不允许缺失模型证据。 */
    private void versions(JsonNode facts) {
        var actual = facts.path("executionVersions");
        var guard = plan.at("/components/guardVersion");
        check("MATCH".equals(text(facts, "versionState")) && guard.isIntegralNumber()
                && guard.equals(actual.path("guardVersion"))
                && text(plan, "promptsDigest").equals(text(actual, "mainPrompt")));
        var models = actual.path("models");
        var stages = facts.at("/usage/stages");
        check(models.isObject() && stages.isArray());
        var seen = new HashSet<String>();
        int calls = 0;
        for (var item : stages) {
            String stage = text(item, "stage");
            String key = "GUARD".equals(stage) ? "small" : "primary";
            check(STAGES.contains(stage) && seen.add(stage) && item.path("calls").asInt() > 0
                    && text(plan.at("/components/models"), key).equals(text(models, stage)));
            calls += item.path("calls").asInt();
        }
        check(seen.size() == models.size() && calls == facts.at("/usage/calls").asInt(-1));
    }

    /** @return 未匹配试次和已过期批次均不能获得判分。 */
    private Score score() {
        check(remaining.isEmpty() && Instant.now().isBefore(expires));
        return new Score(run, passed, failed, unknown, errors);
    }

    /** @return 只有样本和判分标准可比时才计算百分点，禁止按试次总量硬算。 */
    Report report(EvaluationReportVerifier baseline) {
        return compare(score(), baseline == null ? null : baseline.score(),
                baseline != null && criteria.equals(baseline.criteria));
    }

    /** @return 只对两份已核验且全量可评分的同口径首判计算差值。 */
    static Report compare(Score right, Score left, boolean sameCriteria) {
        if (left == null) {
            return new Report(right, null, "SINGLE", null);
        }
        if (!sameCriteria) {
            return new Report(right, left, "DIFFERENT_CRITERIA", null);
        }
        if (!left.complete() || !right.complete()) {
            return new Report(right, left, "INCOMPLETE", null);
        }
        double difference = 100.0 * right.passed() / right.graded() - 100.0 * left.passed() / left.graded();
        return new Report(right, left, "COMPARABLE", difference);
    }
}
