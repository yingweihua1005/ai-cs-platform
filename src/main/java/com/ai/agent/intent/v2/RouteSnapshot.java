package com.ai.agent.intent.v2;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonParser;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;

/**
 * 仅对下一轮有效的版本化状态。只记录来源轮次，不保存原始编号或凭证。
 * MySQL 轮次终态是唯一持久化点，解析失败禁止向前扫描。
 */
@Slf4j
public record RouteSnapshot(int v, String domain, String waitingFor, Long originTurn,
                            long expiresAt, int remainingTurns, String contract, String originRef) {
    static final int VERSION = 2;
    private static final int MAX_BYTES = 8192;
    private static final ObjectMapper JSON = com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES).build();

    /** @return 提交给数据库的有界 JSON，序列化失败使本轮失败。 */
    public String encode() {
        try {
            return JSON.writeValueAsString(this);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("轮次快照序列化失败", failure);
        }
    }

    /** @param raw 紧邻轮快照 @param now 当前毫秒值 @return 未过期且状态自洽的快照，否则无继承 */
    public static RouteSnapshot decode(String raw, long now, DomainCatalog catalog) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            return null;
        }
        try {
            RouteSnapshot state = JSON.readValue(raw, RouteSnapshot.class);
            if (state == null || state.v != VERSION || state.expiresAt <= now) {
                return null;
            }
            var entry = catalog.entries().get(state.domain);
            if (entry == null || !entry.contract().equals(state.contract)) {
                return null;
            }
            boolean pending = state.originTurn == null && state.originRef == null
                    && entry.field().equals(state.waitingFor)
                    && state.remainingTurns == 0;
            boolean focus = state.originTurn != null && state.originTurn > 0
                    && state.waitingFor == null && state.remainingTurns > 0
                    && state.originRef != null && state.originRef.matches(RouteEvidence.ENTITY);
            return pending || focus ? state : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            log.warn("轮次快照无法解析，已停止继承：type={}", invalid.getClass().getSimpleName());
            return null;
        }
    }
}
