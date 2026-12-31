package com.ai.agent.intent.v2;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只记录本轮编号与分句的位置。动机、否定范围、引用和话题关系均由主 Agent 提交。
 * 实例只在本轮使用，编号不进入诊断或快照。
 * @author ai-cs-platform
 */
public final class RouteEvidence {
    static final String CLAUSE = "C[1-9][0-9]{0,2}";
    static final String ENTITY = "E[1-9][0-9]{0,2}";
    private static final Pattern DELIMITER = Pattern.compile("[，,。；;！？!?\\n]+");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final int MAX_TOKEN_LENGTH = 128;
    private final String text;
    private final int clauseCount;
    private final List<Entity> entities = new ArrayList<>();

    /** 编号在多个领域的格式中都合法时，domain 留空，禁止派发。 */
    private record Entity(String ref, String clause, String value, String domain) {
    }

    /** @param input 本轮准入文本 @param catalog 只使用已启用的编号格式 */
    public RouteEvidence(String input, DomainCatalog catalog) {
        text = input.strip();
        List<String> clauses = DELIMITER.splitAsStream(text).filter(s -> !s.isBlank()).toList();
        clauseCount = clauses.size();
        for (int i = 0; i < clauseCount; i++) {
            Matcher matcher = TOKEN.matcher(clauses.get(i));
            while (matcher.find()) {
                String id = matcher.group();
                if (id.length() > MAX_TOKEN_LENGTH) {
                    continue;
                }
                var matches = catalog.entries().values().stream()
                        .filter(entry -> entry.idPattern().matcher(id).matches()).limit(2).toList();
                if (!matches.isEmpty()) {
                    String domain = matches.size() == 1 ? matches.getFirst().code() : null;
                    entities.add(new Entity("E" + (entities.size() + 1), "C" + (i + 1), id, domain));
                }
            }
        }
    }

    /** @return 只标注位置和类型，完整用户文本留在用户消息中。 */
    String index() {
        List<String> refs = new ArrayList<>();
        for (Entity e : entities) {
            refs.add("binding=" + e.ref() + " 编号原值=" + e.value() + " evidence=[\"" + e.clause() + "\"]"
                    + " 编号类型=" + (e.domain() == null ? "不唯一" : e.domain()));
        }
        String single = clauseCount == 1 ? "，所有调用的 evidence 必须为 [\"C1\"]" : "";
        return "分句数=" + clauseCount + single + "，编号=" + refs;
    }

    /** @return 结构化引用均须落在本轮输入中，引用语法由 RouteDecision 先行验证。 */
    boolean validRefs(RouteDecision decision) {
        return decision.evidence().stream().allMatch(ref -> Integer.parseInt(ref.substring(1)) <= clauseCount)
                && decision.exclude().stream().filter(ref -> ref.matches(ENTITY))
                .allMatch(ref -> Integer.parseInt(ref.substring(1)) <= entities.size());
    }

    /** @return 仅给当前工具列出本域编号与分句的对应关系，防止并行调用时复用另一项的凭据。 */
    String references(String domain) {
        return entities.stream().filter(entity -> domain.equals(entity.domain()))
                .map(entity -> entity.value() + " 对应 \"binding\":\"" + entity.ref()
                        + "\",\"evidence\":[\"" + entity.clause() + "\"]")
                .collect(java.util.stream.Collectors.joining("；"));
    }

    /** @return 本轮按类型去重的候选值，不表示用户要求查询。 */
    List<String> candidates(String domain) {
        return entities.stream().filter(e -> domain.equals(e.domain())).map(Entity::value).distinct().toList();
    }

    /** @return 保留每处编号的位置，重复编号可以由模型引用不同的分句。 */
    List<String> bindings(String domain) {
        return entities.stream().filter(e -> domain.equals(e.domain())).map(Entity::ref).toList();
    }

    /** @return 输入只由一个完整编号和可选末尾标点组成时，要求存在紧邻待补凭据。 */
    boolean bare() {
        if (entities.size() != 1) {
            return false;
        }
        String id = entities.getFirst().value();
        return text.equals(id) || text.equals(id + "。") || text.equals(id + "!") || text.equals(id + "！");
    }

    /** @return 当前输入有编号时不能用旧焦点绕开本轮引用校验。 */
    boolean hasEntities() {
        return !entities.isEmpty();
    }

    /** @return 仅解析同一领域的来源位置，不自动选择第一个或最后一个对象。 */
    String resolve(String domain, String ref) {
        return entities.stream().filter(e -> e.ref().equals(ref) && domain.equals(e.domain()))
                .map(Entity::value).findFirst().orElse(null);
    }

    /** @return 校验绑定、对象值、类型、分句。P1 只能对应唯一待补值。 */
    String sourceRef(RouteDecision decision, String id) {
        boolean slot = RouteRun.PENDING.equals(decision.binding());
        if (slot && candidates(decision.domain()).size() != 1) {
            return null;
        }
        return entities.stream().filter(e -> (slot || e.ref().equals(decision.binding()))
                        && decision.domain().equals(e.domain()) && id.equals(e.value())
                        && decision.evidence().contains(e.clause()))
                .map(Entity::ref).findFirst().orElse(null);
    }

    /** @return 同一值被多次提及、或通过 P1 绑定时也不能绕过已声明的排除。 */
    boolean excluded(String id, Set<String> exclusions) {
        return entities.stream().anyMatch(e -> e.value().equals(id) && exclusions.contains(e.ref()));
    }

    /** @return 同域或领域不明确的排除项都可能落在集合中，不能据此批准全量查询。 */
    boolean excludesObject(String domain, Set<String> exclusions) {
        return entities.stream().anyMatch(e -> exclusions.contains(e.ref())
                && (e.domain() == null || domain.equals(e.domain())));
    }

    /** @return 检索只能引用用户原文片段，禁止向知识库发送业务编号。 */
    boolean supportsQuery(String query) {
        return !query.isBlank() && text.contains(query) && entities.stream().noneMatch(e -> query.contains(e.value()));
    }
}
