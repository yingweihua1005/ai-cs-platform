package com.ai.guard;

import java.util.List;

/**
 * 守卫最终决策：一轮输入经过快筛（+ 可能的两段复核 + 可能的剥离）后的完整结论
 * （tasks §5 + 守卫增强 D-GM-2/4）。
 *
 * <p>携带诊断节点需要的全部事实（动作、命中规则/词条、两段复核结论、剥离数量、耗时），
 * 由调用方（两条轮次链路）写进 {@code turn_diagnostic.detail_json} 的 guard 节点。
 *
 * @author ai-cs-platform
 */
@lombok.Value
public class GuardDecision {

    /** 最终处置：PASS / SANITIZE / BLOCK（判定流向单向，只收紧不放松）。 */
    GuardAction action;

    /** 触发判定的命中列表（PASS 时为空表；BLOCK 可能是规则命中、词条命中或复核升级）。 */
    List<GuardHit> hits;

    /** 第一段·攻击复核结论；null = 未进复核（PASS / 规则直拦时）。 */
    ReviewOutcome review;

    /** 第二段·内容复核结论（D-GM-2）；null = 未发生（攻击复核 ATTACK / 未进复核时）。 */
    ReviewOutcome contentReview;

    /** 净化文本：仅 SANITIZE 时非空，替代原文进主模型（D-G-2：落库仍存原文）。 */
    String sanitizedText;

    /** 剥离掉的危险片段数量（SANITIZE 时 ≥1）。 */
    int strippedCount;

    /** 本次复核附带的多轮上下文轮数（D-GM-4，0 = 无上下文），进诊断节点。 */
    int reviewContextTurns;

    /** 守卫总耗时（毫秒，含两段复核），进诊断节点。 */
    long totalMs;

    /**
     * 全参构造器（显式声明）：Lombok 规则——存在任一显式构造器时 @Value 不再生成全参构造，
     * 因此手写与字段完全对应的构造器（新增字段时必须同步维护本构造器）。
     *
     * @param action             最终处置
     * @param hits               命中列表
     * @param review             攻击复核结论（可 null）
     * @param contentReview      内容复核结论（可 null）
     * @param sanitizedText      净化文本（SANITIZE 时非空）
     * @param strippedCount      剥离片段数
     * @param reviewContextTurns 复核附带的上下文轮数
     * @param totalMs            总耗时
     */
    public GuardDecision(GuardAction action, List<GuardHit> hits, ReviewOutcome review,
                         ReviewOutcome contentReview, String sanitizedText, int strippedCount,
                         int reviewContextTurns, long totalMs) {
        this.action = action;
        this.hits = hits;
        this.review = review;
        this.contentReview = contentReview;
        this.sanitizedText = sanitizedText;
        this.strippedCount = strippedCount;
        this.reviewContextTurns = reviewContextTurns;
        this.totalMs = totalMs;
    }

    /**
     * 兼容构造器：无内容复核、无上下文的既有调用点（单测）继续可用。
     *
     * @param action        最终处置
     * @param hits          命中列表
     * @param review        攻击复核结论（可 null）
     * @param sanitizedText 净化文本（SANITIZE 时非空）
     * @param strippedCount 剥离片段数
     * @param totalMs       总耗时
     */
    public GuardDecision(GuardAction action, List<GuardHit> hits, ReviewOutcome review,
                         String sanitizedText, int strippedCount, long totalMs) {
        this(action, hits, review, null, sanitizedText, strippedCount, 0, totalMs);
    }
}
