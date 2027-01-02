package com.ai.knowledge;

import java.util.List;

/**
 * 8083 {@code POST /api/v1/integration/context/pack} 的响应结果（R2）。
 *
 * <p><b>为什么用 record 而不是直接透传 JsonNode</b>：8083 的响应字段是外部契约，
 * 用类型化结构能让「契约漂移」在编译期与单测里暴露（缺字段即解析失败），
 * 而不是等到工具返回值拼装时才发现少了个字段。
 *
 * <p><b>平台不做二次解释</b>（spec Req 3）：{@code decision} / {@code confidence} /
 * {@code guidance} 是 8083 单点裁决的结果，平台原样透传给模型，**不改写、不裁剪、不重排**，
 * 也不在平台侧重新解释判定语义（例如不把 {@code ESCALATE} 转成自己的话术）。
 *
 * @param query         8083 回显的检索词（应与平台发出的逐字符相同，可用于自证未改写）
 * @param decision      检索判定：ANSWER_FROM_EVIDENCE / ESCALATE / BLOCKED_BY_POLICY
 * @param confidence    判定置信度：HIGH / MEDIUM / LOW
 * @param guidance      8083 给模型的作答指引（原样透传）
 * @param packed        带 {@code [n]} 引用编号的拼装文本（可直接注入 prompt）
 * @param blocks        证据块列表，含溯源三元组与引用编号
 * @param conflicts     知识冲突提示（8083 侧多来源矛盾时给出）
 * @param totalChars    实际注入字符数
 * @param truncated     是否发生截断
 * @param blockCount    证据块数量
 * @param droppedBlocks 因预算不足被丢弃的块数（8083 丢弃而非截断，见 design §7 事实）
 * @param elapsedMs     8083 侧检索耗时（毫秒）
 * @param topK          8083 实际生效的 topK（已夹取到 [1,10]）
 * @author ai-cs-platform
 */
public record KnowledgePackResult(
        String query,
        String decision,
        String confidence,
        String guidance,
        String packed,
        List<Block> blocks,
        List<String> conflicts,
        int totalChars,
        boolean truncated,
        int blockCount,
        int droppedBlocks,
        long elapsedMs,
        int topK) {

    /**
     * 单个证据块（8083 {@code blocks[]} 元素）。
     *
     * <p>诊断节点<b>不落库、不改写</b>单块原文：{@code content} 只在当轮工具返回值里透传给模型，
     * 诊断节点只记 {@code documentId}（见 {@link KnowledgeDiagnostics}），不记正文。
     *
     * @param citation   引用编号（对应 packed 里的 {@code [n]}）；8083 返回的是数字而非字符串
     * @param refId      8083 内部引用 id
     * @param documentId 文档 id（诊断与溯源用）
     * @param chunkId    分块 id
     * @param title      文档标题
     * @param section    章节
     * @param chunkIndex 分块序号
     * @param score      相关性分数
     * @param chars      本块字符数
     * @param content    单块正文，在线质检仅保留整体核实的 packed
     * @param excerpt    摘要片段
     */
    public record Block(
            int citation,
            String refId,
            String documentId,
            String chunkId,
            String title,
            String section,
            int chunkIndex,
            double score,
            int chars,
            String content,
            String excerpt) {
    }

    /**
     * 是否判定为「有依据可答」。
     *
     * <p>注意：这只是给诊断与指标打标签用的便捷判断，<b>不是</b>平台对判定的二次解释——
     * 工具返回值里 {@code decision} 永远原样输出，模型看到的是 8083 的原始判定与 guidance。
     *
     * @return true 表示 decision 为 ANSWER_FROM_EVIDENCE
     */
    public boolean answerable() {
        return "ANSWER_FROM_EVIDENCE".equals(decision);
    }
}
