package com.ai.knowledge;

import com.ai.config.AiCsProperties;
import com.ai.memory.ToolIdentity;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 知识检索工具（R2）：向模型暴露 {@code search_knowledge}。
 *
 * <p><b>工具形态</b>：与既有 {@code MemoryTools.save/search} 完全一致——{@code @Tool} 注解方法
 * + {@link RuntimeContext} 取身份 + 返回 {@code String}。本地工具沿用 {@code @Tool(name=...)}
 * 原名，**不带 MCP 客户端前缀**（{@code toolPrefix()} 只作用于 MCP 工具）。
 *
 * <p><b>入参只有 {@code query}</b>（D4，用户拍板）：{@code topK} 与 {@code budget} 恒取
 * 配置，**不暴露给模型**——少一个可幻觉参数、召回体积可预算、同一 query 行为恒定
 * （利于 R5 做可复现评测）。工具签名里也**没有**租户/用户/知识空间参数，
 * 模型伪造身份参数无效（SDK schema 会丢弃未声明字段）。
 *
 * <p><b>失败语义</b>（spec Req 4）：检索不可用时抛 {@link KnowledgeUnavailableException}，
 * 由 SDK 转为 {@code ToolResultState.ERROR}——**绝不**返回空结果冒充「无命中」，
 * 否则模型会把「检索挂了」当成「知识库里没有」从而编造政策。
 *
 * <p><b>判定原样透传</b>（spec Req 3）：返回值里的 {@code decision} / {@code confidence} /
 * {@code guidance} / {@code packed} 全部照抄 8083，平台不做二次解释——
 * 判定语义由 8083 单点裁决。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeTools {

    /** 证据不足时模型仍可能看到真实片段，须保留原有的转人工建议。 */
    private static final String ESCALATE = "ESCALATE";

    private final KnowledgeSearchService searchService;
    private final AiCsProperties properties;

    /**
     * 检索平台知识库（政策、流程、规则等），返回带引用编号的证据块与 8083 的作答判定。
     *
     * <p><b>触发语义</b>：由模型自主判断。涉及平台政策/流程/规则类问题（退货政策、退款时效、
     * 售后规则等）时应当先调用本工具拿到依据再作答。
     *
     * <p><b>返回值怎么用</b>：{@code packed} 里的每个证据块带 {@code [n]} 编号，
     * 回答时须标注引用编号；{@code decision=ESCALATE} 表示知识库无足够依据，
     * 此时**不得凭引用块编造**，应如实告知或建议转人工。
     *
     * @param query 检索词（自然语言）。平台原样送 8083，不做改写
     * @param ctx   SDK 注入的运行时上下文（取 turnId 做诊断归属、租户做配额键）
     * @return 含判定、置信度、作答指引与带编号证据块的文本
     * @throws KnowledgeUnavailableException 检索不可用（由 SDK 转为 ERROR）
     */
    @Tool(name = "search_knowledge", description =
            "检索平台知识库（政策、流程、规则）。涉及平台政策/流程/规则类问题时先调用本工具拿依据再作答。"
                    + "返回带 [n] 引用编号的证据块与判定：decision=ANSWER_FROM_EVIDENCE 时可依据引用块作答并标注编号；"
                    + "decision=ESCALATE 表示知识库无足够依据，此时不要编造，如实告知或建议转人工。"
                    + "query 只截取一个不含业务编号的原文连续片段，禁止拼接或改写。", readOnly = true)
    public String search(@ToolParam(name = "query", description = "检索词，原文中的一个连续片段，排除业务编号")
                         String query,
                         RuntimeContext ctx) {
        if (query == null || query.isBlank()) {
            // 空白 query 直接拒绝，不请求 8083：8083 对空 query 返回业务错误（实测 code=4100），
            // 白白消耗一次调用配额与审计记录
            return "检索词为空，未执行检索。请提供具体的政策或流程问题。";
        }

        // 身份取自 RuntimeContext（平台注入）：工具签名不暴露 tenant/user 参数，模型无法伪造。
        // turnId 用于诊断归属；缺失时诊断记录被丢弃但检索照常执行（不因观测数据阻断业务）。
        Long turnId = readTurnId(ctx);
        long tenantId = readTenantId(ctx);

        // 失败直接抛出：SDK 会把异常转成 ToolResultState.ERROR，模型能区分「检索挂了」与「没检索到」。
        // 这里**不做 catch 转文本**——那正是 spec Req 4 禁止的「把不可用伪装成无命中」。
        var retrieval = com.ai.diagnostic.TurnTrace.from(ctx).child("RAG", "知识库检索");
        retrieval.linkQuery(query);
        retrieval.attr("query", query);
        try (var scope = retrieval.enter()) {
            KnowledgePackResult result = searchService.search(query, turnId, tenantId);
            retrieval.attr("confidence", KnowledgeMetrics.confidenceLabel(result.confidence())).attr("blockCount", result.blockCount())
                    .attr("truncated", result.truncated()).attr("droppedBlocks", result.droppedBlocks());
            retrieval.blocks(result.blocks());
            retrieval.finish("OK", KnowledgeMetrics.decisionLabel(result.decision()));
            String formatted = format(result);
            // 仅送达模型的材料可供核查。低置信度保留原判定，拦截结果不作为知识来源。
            boolean visible = result.answerable() || ESCALATE.equals(result.decision());
            retrieval.returned(formatted, visible ? result.packed() : null);
            return formatted;
        } catch (KnowledgeUnavailableException failure) {
            retrieval.finish("FAILED", failure.getReason().name());
            throw failure;
        }
    }

    /**
     * 把检索结果格式化成模型可直接消费的文本。
     *
     * <p><b>原样透传纪律</b>：{@code decision} / {@code confidence} / {@code guidance} /
     * {@code packed} 逐字符照抄，平台不加自己的解释——判定语义由 8083 单点裁决，
     * 平台二次解释等于引入第二个判定源，两者不一致时无法归因。
     *
     * @param result 检索结果
     * @return 格式化文本
     */
    private String format(KnowledgePackResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("【检索判定】decision=").append(result.decision())
                .append(" confidence=").append(result.confidence()).append('\n');
        if (result.guidance() != null && !result.guidance().isBlank()) {
            sb.append("【作答指引】").append(result.guidance()).append('\n');
        }
        if (result.conflicts() != null && !result.conflicts().isEmpty()) {
            // 知识冲突：8083 侧发现多来源矛盾时给出，模型作答时须注意
            sb.append("【知识冲突】").append(String.join("；", result.conflicts())).append('\n');
        }
        sb.append("【证据块】共 ").append(result.blockCount()).append(" 块");
        if (result.droppedBlocks() > 0) {
            // 明确告知有块因预算被丢弃：否则模型可能以为「只有这些依据」，
            // 而实际上是因为预算不足丢了（8083 丢弃而非截断，见 design §7）
            sb.append("（另有 ").append(result.droppedBlocks()).append(" 块因预算不足被丢弃）");
        }
        sb.append('\n');
        if (result.packed() == null || result.packed().isBlank()) {
            sb.append("（无证据块内容）\n");
        } else {
            // packed 带 [n] 编号，逐字符原样输出
            sb.append(result.packed()).append('\n');
        }
        return sb.toString();
    }

    /**
     * 从 {@link RuntimeContext} 读 {@code turnId}（诊断归属用）。
     *
     * <p>{@code HarnessAgentRuntime.java:520} 已 {@code ctx.put("turnId", turnId)}。
     * SDK 会复制 RuntimeContext，但**读**不受影响（复制的是副本，值一样）。
     *
     * @param ctx 运行时上下文
     * @return turnId；缺失或类型不符时返回 null（诊断记录丢弃，业务不受影响）
     */
    private Long readTurnId(RuntimeContext ctx) {
        if (ctx == null) {
            return null;
        }
        Object raw = ctx.get("turnId");
        if (raw instanceof Long l) {
            return l;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                // 类型不符按缺失处理：诊断归属不了就丢弃，不猜
                return null;
            }
        }
        return null;
    }

    /**
     * 从 {@link RuntimeContext} 读租户 ID（配额键）。
     *
     * <p>用户键在 {@code HarnessAgentRuntime} 里被构造成 {@code tenantId:userId} 复合形式，
     * 这里拆出租户段。**fail-open 而非 fail-closed**：身份缺失时用 0 兜底——
     * 配额键只影响限流粒度，不影响数据隔离（8083 侧可见范围由凭证决定，与本值无关），
     * 因此不值得因它让检索整体失败。
     *
     * @param ctx 运行时上下文
     * @return 租户 ID；无法解析时返回 0
     */
    private long readTenantId(RuntimeContext ctx) {
        try {
            return ToolIdentity.from(ctx).tenantId();
        } catch (RuntimeException e) {
            // 配额键退化为 0：所有身份缺失的检索共用一个配额桶，仍受频率与并发上限保护
            log.warn("检索工具无法解析租户身份，配额键退化为 0：{}", e.getClass().getSimpleName());
            return 0L;
        }
    }
}
