package com.ai.agent.intent.v2;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.Set;

/** 单次调用的用户意图。仅引用本轮证据，未注册领域、未知枚举或多余字段均不能授权。 */
record RouteDecision(String domain, Action action, Relation relation, List<String> evidence,
                     String binding, Set<String> exclude) {
    enum Action {
        /** 详情。 */
        DETAIL,
        /** 咨询。 */
        EXPLAIN,
        /** 停止当前任务。 */
        STOP,
        /** 申请变更。 */
        REQUEST_CHANGE,
        /** 列表。 */
        LIST,
        /** 认证用户范围内的精确计数。 */
        COUNT,
        /** 按发现契约执行的普通只读操作。 */
        READ
    }
    enum Relation {
        /** 新任务。 */
        NEW,
        /** 沿用焦点。 */
        FOLLOW_UP,
        /** 补充编号。 */
        SUPPLY,
        /** 纠正对象。 */
        CORRECT,
        /** 切换目标。 */
        SWITCH,
        /** 结束对话任务。 */
        STOP
    }

    private static final String BINDING = "(|P1|F1|E[1-9][0-9]{0,2})";
    private static final int MAX_REFS = 16;
    private static final Set<String> FIELDS = Set.of("domain", "action", "relation", "evidence", "binding", "exclude");
    private static final JsonMapper CODEC = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    /** @param raw 实际工具调用的附加参数 @return 已通过结构与上限校验的声明 */
    static RouteDecision parse(Object raw, DomainCatalog catalog) {
        if (!(raw instanceof java.util.Map<?, ?> input)) {
            throw new RejectedException(raw == null ? "MISSING_INTENT" : "INTENT_TYPE");
        }
        if (!FIELDS.equals(input.keySet())) {
            throw new RejectedException("INTENT_FIELDS");
        }
        try {
            RouteDecision decision = CODEC.convertValue(raw, RouteDecision.class);
            if (!DomainCatalog.GENERAL.equals(decision.domain)) {
                catalog.require(decision.domain);
            }
            boolean clausesValid = decision.evidence.stream().allMatch(RouteDecision::validClause);
            if (decision.evidence.isEmpty() || decision.evidence.size() > MAX_REFS || !clausesValid) {
                throw new RejectedException("INVALID_CLAUSE");
            }
            if (!decision.binding.matches(BINDING)) {
                throw new RejectedException("INVALID_BINDING");
            }
            boolean excludedValid = decision.exclude.stream().allMatch(ref -> validExclusion(ref, catalog));
            if (decision.exclude.size() > MAX_REFS || !excludedValid) {
                throw new RejectedException("INVALID_EXCLUSION");
            }
            return decision;
        } catch (IllegalArgumentException malformed) {
            // 异常对象可能包含用户输入，统一对外返回静态原因码。
            throw new RejectedException("INTENT_FORMAT");
        }
    }

    /** @return 非空分句编号。 */
    private static boolean validClause(String ref) {
        return ref != null && ref.matches(RouteEvidence.CLAUSE);
    }

    /** @return 只允许受控领域或本轮对象编号。 */
    private static boolean validExclusion(String ref, DomainCatalog catalog) {
        return ref != null && (catalog.entries().containsKey(ref) || ref.matches(RouteEvidence.ENTITY));
    }

    /** 中止当前批次的受控错误，消息只允许内部原因码，禁止拼接参数。 */
    static final class RejectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** @param code 固定诊断码 */
        RejectedException(String code) {
            super(code);
        }
    }
}
