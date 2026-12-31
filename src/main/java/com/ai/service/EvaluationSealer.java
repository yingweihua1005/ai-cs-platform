package com.ai.service;

import com.ai.common.EvaluationWire;
import com.ai.entity.EvalTrial;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * 用已提交终态生成只签发一次的原件。未执行的步骤不补造用量、守卫或动作。
 * @author ai-cs-platform
 */
final class EvaluationSealer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SEALED_AT = "sealedAt";
    private static final java.util.Set<String> INCOMPLETE = java.util.Set.of("INTERRUPTED", "FAILED");
    private static final int LIMIT = 131072;

    private EvaluationSealer() {
    }

    /** 完整答复必须有终态事实，拒绝为丢失事实的成功答复补签。 */
    static byte[] receipt(EvalTrial row, Instant now) {
        if (row.getTerminalFacts() != null) {
            return materialize(row.getTerminalFacts(), now);
        }
        String status = row.getTerminalStatus();
        if (status == null || !INCOMPLETE.contains(status)) {
            throw new IllegalStateException("缺少已提交的评测事实");
        }
        var facts = JSON.createObjectNode();
        facts.put("protocol", EvaluationWire.PROTOCOL).put("status", status)
                .put("runId", row.getRunId()).put("trialId", row.getTrialId())
                .put("turnId", row.getTurnId().toString()).put("sessionId", row.getSessionId().toString())
                .put("executionId", row.getExecutionId()).put("projectKey", row.getProjectKey())
                .put("targetKey", row.getTargetKey()).put("principalRef", row.getPrincipalRef())
                .put("grantVersion", row.getGrantVersion()).put("questionDigest", row.getQuestionDigest())
                .put("manifestDigest", row.getManifestDigest()).put("admissionDigest", row.getManifestDigest())
                .put("environment", row.getAdmittedEnvironment()).put("build", row.getAdmittedBuild())
                .put("terminalAt", row.getTerminalAt().toInstant(ZoneOffset.UTC).toString())
                .put("expiresAt", row.getExpiresAt().toInstant(ZoneOffset.UTC).toString())
                .put("diagnosticState", "PARTIAL").put("versionState", "UNKNOWN");
        facts.putArray("missing").add("USAGE").add("ROUTING").add("GUARD");
        return materialize(bytes(facts), now);
    }

    /** 仅裁剪非评分字段。必需事实超限进入显式不可用状态，不能回滚已完成的业务终态。 */
    static byte[] materialize(byte[] pending, Instant now) {
        try {
            if (!(JSON.readTree(pending) instanceof ObjectNode data) || data.has(SEALED_AT)
                    || !data.hasNonNull("terminalAt") || !data.hasNonNull("status")) {
                throw new IllegalArgumentException("待签发事实不完整或重复封存");
            }
            data.put(SEALED_AT, now.toString());
            byte[] result = bytes(data);
            if (result.length > LIMIT) {
                data.remove("attemptedActions");
                data.put("diagnosticState", "TRUNCATED");
                result = bytes(data);
            }
            if (result.length > LIMIT) {
                throw new IllegalStateException("评测回执必需字段超限");
            }
            return result;
        } catch (IOException malformed) {
            throw new IllegalArgumentException("评测事实不可解析", malformed);
        }
    }

    /** 直接持久化签名使用的 UTF-8 字节。 */
    private static byte[] bytes(ObjectNode data) {
        try {
            return JSON.writeValueAsBytes(data);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("评测事实不可编码", invalid);
        }
    }
}
